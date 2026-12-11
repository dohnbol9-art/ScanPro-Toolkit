package com.example.ui.components

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ScanProApp
import com.example.monetization.AdManager
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.LoadAdError
import kotlinx.coroutines.delay

private val BANNER_RETRY_DELAYS_MS = longArrayOf(10_000L, 20_000L, 40_000L, 60_000L, 60_000L)

/**
 * Responsive Anchored Adaptive Google AdMob Banner Ad View.
 * Automatically adapts to phones, foldables, tablets, and orientation changes,
 * waits for SDK initialization, retries failed loads with backoff, and honors lifecycle events.
 */
@Composable
fun BannerAdView(
    modifier: Modifier = Modifier,
    adUnitId: String = AdManager.BANNER_AD_UNIT_ID
) {
    if (LocalInspectionMode.current) return

    val adManager = ScanProApp.instance.adManager
    val isAdsEnabled by adManager.isAdsEnabled.collectAsStateWithLifecycle()
    val isSdkInitialized by adManager.isSdkInitialized.collectAsStateWithLifecycle()
    if (!isAdsEnabled) return

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .wrapContentHeight(),
        contentAlignment = Alignment.Center
    ) {
        val availableWidthDp = maxWidth.value.toInt().coerceAtLeast(280)
        // Clamp adaptive banner width to sensible tablet leaderboard max (728dp) on huge screens
        val adWidthDp = availableWidthDp.coerceAtMost(728)

        val adaptiveSize = remember(adWidthDp, context) {
            try {
                AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(context, adWidthDp)
            } catch (e: Exception) {
                AdSize.BANNER
            }
        }

        key(adWidthDp, adUnitId) {
            var isAdLoaded by remember { mutableStateOf(false) }
            var hasFailed by remember { mutableStateOf(false) }
            var isLoading by remember { mutableStateOf(false) }
            var retryAttempt by remember { mutableIntStateOf(0) }
            var adViewRef by remember { mutableStateOf<AdView?>(null) }

            // Load banner once SDK is initialized and re-trigger whenever hasFailed is cleared for retry
            LaunchedEffect(adViewRef, isSdkInitialized, hasFailed, retryAttempt) {
                val view = adViewRef ?: return@LaunchedEffect
                if (isSdkInitialized && !isAdLoaded && !hasFailed && !isLoading) {
                    isLoading = true
                    try {
                        view.loadAd(AdRequest.Builder().build())
                    } catch (e: Exception) {
                        isLoading = false
                        hasFailed = true
                        Log.e("BannerAdView", "Error requesting banner ad", e)
                    }
                }
            }

            // Exponential backoff retry if banner fails to load (e.g., temporary NO_FILL or offline)
            LaunchedEffect(hasFailed, retryAttempt, isSdkInitialized) {
                if (hasFailed && isSdkInitialized && !isAdLoaded && retryAttempt < BANNER_RETRY_DELAYS_MS.size) {
                    val waitMs = BANNER_RETRY_DELAYS_MS[retryAttempt]
                    delay(waitMs)
                    retryAttempt += 1
                    hasFailed = false
                }
            }

            DisposableEffect(lifecycleOwner, adViewRef) {
                val observer = LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_RESUME -> {
                            runCatching { adViewRef?.resume() }
                            if (hasFailed && !isAdLoaded) {
                                retryAttempt = 0
                                hasFailed = false
                            }
                        }
                        Lifecycle.Event.ON_PAUSE -> runCatching { adViewRef?.pause() }
                        else -> Unit
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    lifecycleOwner.lifecycle.removeObserver(observer)
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        if (isAdLoaded) MaterialTheme.colorScheme.surfaceContainerLowest else Color.Transparent
                    ),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (isAdLoaded) {
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                    )
                }

                Box(
                    modifier = Modifier
                        .width(adWidthDp.dp)
                        .then(
                            if (hasFailed && !isAdLoaded) Modifier.height(0.dp) else Modifier.wrapContentHeight()
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxWidth(),
                        factory = { ctx ->
                            AdView(ctx).apply {
                                setAdSize(adaptiveSize)
                                this.adUnitId = adUnitId
                                adListener = object : AdListener() {
                                    override fun onAdLoaded() {
                                        super.onAdLoaded()
                                        isLoading = false
                                        isAdLoaded = true
                                        hasFailed = false
                                        retryAttempt = 0
                                        Log.d("BannerAdView", "Adaptive banner loaded (${adWidthDp}dp)")
                                    }

                                    override fun onAdFailedToLoad(error: LoadAdError) {
                                        super.onAdFailedToLoad(error)
                                        isLoading = false
                                        isAdLoaded = false
                                        hasFailed = true
                                        Log.w(
                                            "BannerAdView",
                                            "Banner failed to load: ${error.message} (code ${error.code}, domain ${error.domain})"
                                        )
                                    }
                                }
                                adViewRef = this
                            }
                        },
                        onRelease = { adView ->
                            adViewRef = null
                            try {
                                adView.destroy()
                            } catch (e: Exception) {
                                Log.e("BannerAdView", "Error destroying banner ad", e)
                            }
                        }
                    )
                }
            }
        }
    }
}
