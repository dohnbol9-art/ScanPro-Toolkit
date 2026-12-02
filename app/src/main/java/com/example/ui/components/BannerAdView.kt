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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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

/**
 * Responsive Anchored Adaptive Google AdMob Banner Ad View.
 * Automatically adapts to phones, foldables, tablets, and orientation changes,
 * honors lifecycle resume/pause/destroy, and collapses cleanly on failure or ad-free mode.
 */
@Composable
fun BannerAdView(
    modifier: Modifier = Modifier,
    adUnitId: String = AdManager.BANNER_AD_UNIT_ID
) {
    if (LocalInspectionMode.current) return

    val isAdsEnabled by ScanProApp.instance.adManager.isAdsEnabled.collectAsStateWithLifecycle()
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

        val adaptiveSize = remember(adWidthDp) {
            try {
                AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(context, adWidthDp)
            } catch (e: Exception) {
                AdSize.BANNER
            }
        }

        key(adWidthDp, adUnitId) {
            var isAdLoaded by remember { mutableStateOf(false) }
            var hasFailed by remember { mutableStateOf(false) }
            var adViewRef by remember { mutableStateOf<AdView?>(null) }

            DisposableEffect(lifecycleOwner, adViewRef) {
                val observer = LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_RESUME -> runCatching { adViewRef?.resume() }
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
                                        isAdLoaded = true
                                        hasFailed = false
                                        Log.d("BannerAdView", "Adaptive banner loaded (${adWidthDp}dp)")
                                    }

                                    override fun onAdFailedToLoad(error: LoadAdError) {
                                        super.onAdFailedToLoad(error)
                                        isAdLoaded = false
                                        hasFailed = true
                                        Log.w("BannerAdView", "Banner failed to load: ${error.message} (code ${error.code})")
                                    }
                                }
                                adViewRef = this
                                try {
                                    loadAd(AdRequest.Builder().build())
                                } catch (e: Exception) {
                                    hasFailed = true
                                    Log.e("BannerAdView", "Error requesting banner ad", e)
                                }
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
