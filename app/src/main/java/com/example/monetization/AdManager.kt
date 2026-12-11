package com.example.monetization

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.lang.ref.WeakReference
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.appopen.AppOpenAd
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Date

/**
 * Centralized Google AdMob Manager for Scan Pro Toolkit.
 * Handles App Open, Adaptive Banner, Interstitial, and Rewarded Ads with:
 * - Single SDK initialization & automatic preloading
 * - 4-hour ad expiration checks
 * - Duplicate request & duplicate display prevention
 * - Launch grace period & user-friendly cooldown throttling
 * - Safe main-thread execution & activity validity checks
 * - Rewarded 30-minute Ad-Free Pass persistence
 */
class AdManager(private val application: Application) :
    Application.ActivityLifecycleCallbacks,
    DefaultLifecycleObserver {

    companion object {
        private const val TAG = "AdManager"
        private const val PREFS_NAME = "scanpro_ad_prefs"
        private const val KEY_AD_FREE_UNTIL = "ad_free_until_ms"

        // Production AdMob IDs
        const val ADMOB_APP_ID = "ca-app-pub-5393167223448532~1166515038"
        const val APP_OPEN_AD_UNIT_ID = "ca-app-pub-5393167223448532/9036501854"
        const val BANNER_AD_UNIT_ID = "ca-app-pub-5393167223448532/2166281647"
        const val INTERSTITIAL_AD_UNIT_ID = "ca-app-pub-5393167223448532/1338292460"
        const val REWARDED_AD_UNIT_ID = "ca-app-pub-5393167223448532/7712129121"

        // User-friendly frequency & timing safeguards
        const val MIN_LAUNCH_GRACE_MS = 20_000L
        const val MIN_INTERSTITIAL_INTERVAL_MS = 60_000L
        const val MIN_APP_OPEN_INTERVAL_MS = 60_000L
        const val MIN_BACKGROUND_TIME_FOR_APP_OPEN_MS = 10_000L
        const val COLD_START_APP_OPEN_WINDOW_MS = 3_500L
        const val AD_EXPIRATION_HOURS = 4L
        const val REWARDED_AD_FREE_DURATION_MS = 30 * 60 * 1000L // 30 minutes
        private const val MAX_RETRY_ATTEMPTS = 4
        private val RETRY_DELAYS_MS = longArrayOf(5_000L, 15_000L, 30_000L, 60_000L)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy {
        application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private var isProOverride = false
    private val appLaunchTime = System.currentTimeMillis()

    private val _isSdkInitialized = MutableStateFlow(false)
    val isSdkInitialized: StateFlow<Boolean> = _isSdkInitialized.asStateFlow()

    private val _isAdsEnabled = MutableStateFlow(true)
    val isAdsEnabled: StateFlow<Boolean> = _isAdsEnabled.asStateFlow()

    private val _adFreeRemainingMinutes = MutableStateFlow(0)
    val adFreeRemainingMinutes: StateFlow<Int> = _adFreeRemainingMinutes.asStateFlow()

    private val _isRewardedAdReady = MutableStateFlow(false)
    val isRewardedAdReady: StateFlow<Boolean> = _isRewardedAdReady.asStateFlow()

    private val _isRewardedAdLoading = MutableStateFlow(false)
    val isRewardedAdLoading: StateFlow<Boolean> = _isRewardedAdLoading.asStateFlow()

    // Activity & lifecycle state
    private var currentActivity: Activity? = null
    private var isShowingAd = false
    private var backgroundTimestamp = 0L
    private var suppressAppOpenUntil = 0L
    private var isScannerActive = false
    private var hasAttemptedColdStartAppOpen = false

    // Interstitial state
    private var interstitialAd: InterstitialAd? = null
    private var isInterstitialLoading = false
    private var interstitialLoadTime = 0L
    private var lastInterstitialShownTime = 0L
    private var scanCountSinceLastAd = 0
    private var interstitialRetryAttempt = 0
    private var interstitialRetryRunnable: Runnable? = null

    // App Open state
    private var appOpenAd: AppOpenAd? = null
    private var isAppOpenLoading = false
    private var appOpenLoadTime = 0L
    private var lastAppOpenShownTime = 0L
    private var appOpenRetryAttempt = 0
    private var appOpenRetryRunnable: Runnable? = null

    // Rewarded state
    private data class PendingRewardedRequest(
        val activityRef: WeakReference<Activity>,
        val onRewardEarned: () -> Unit,
        val onDismissed: (rewarded: Boolean) -> Unit,
        val onUnavailable: (String) -> Unit
    )

    private var rewardedAd: RewardedAd? = null
    private var rewardedLoadTime = 0L
    private var rewardedRetryAttempt = 0
    private var rewardedRetryRunnable: Runnable? = null
    private var lastRewardedErrorMessage: String? = null
    private var pendingRewardedRequest: PendingRewardedRequest? = null
    private var pendingRewardedTimeoutRunnable: Runnable? = null

    private var adFreeTickRunnable: Runnable? = null

    init {
        refreshAdFreeStatus()
        application.registerActivityLifecycleCallbacks(this)
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
        initializeMobileAds()
    }

    private fun initializeMobileAds() {
        try {
            MobileAds.initialize(application) { initStatus ->
                Log.d(TAG, "AdMob MobileAds initialized: ${initStatus.adapterStatusMap}")
                runOnMain {
                    _isSdkInitialized.value = true
                    preloadAds()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize AdMob MobileAds", e)
            runOnMain {
                _isSdkInitialized.value = true
            }
        }
    }

    fun preloadAds() {
        refreshAdFreeStatus()
        if (!_isSdkInitialized.value) return
        // Always keep rewarded ad ready so user can opt into Ad-Free Pass anytime
        loadRewardedAd()
        if (!_isAdsEnabled.value) return
        loadInterstitial()
        loadAppOpenAd()
    }

    fun setPremiumStatus(isPro: Boolean) {
        isProOverride = isPro
        refreshAdFreeStatus()
        if (!_isAdsEnabled.value) {
            clearPendingNonRewardedAds()
            Log.d(TAG, "Ads disabled: premium/ad-free active")
        } else {
            preloadAds()
        }
    }

    fun setScannerScreenActive(active: Boolean) {
        isScannerActive = active
    }

    /**
     * Suppresses App Open Ad temporarily when the user opens an external system UI
     * (Photo Picker, Share Sheet, Browser, Permission Prompt, Settings).
     */
    fun suppressAppOpenForExternalIntent(durationMs: Long = 60_000L) {
        suppressAppOpenUntil = System.currentTimeMillis() + durationMs
    }

    private fun clearPendingNonRewardedAds() {
        interstitialAd = null
        appOpenAd = null
        interstitialRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        appOpenRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        interstitialRetryRunnable = null
        appOpenRetryRunnable = null
    }

    /**
     * Refreshes temporary Ad-Free Pass state from persisted timestamp and schedules live updates.
     */
    fun refreshAdFreeStatus(): Boolean {
        val now = System.currentTimeMillis()
        val adFreeUntil = prefs.getLong(KEY_AD_FREE_UNTIL, 0L)
        val isAdFreeActive = adFreeUntil > now
        val remainingMins = if (isAdFreeActive) {
            ((adFreeUntil - now + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
        } else {
            0
        }
        _adFreeRemainingMinutes.value = remainingMins
        val shouldEnableAds = !isProOverride && !isAdFreeActive
        val wasDisabled = !_isAdsEnabled.value
        if (_isAdsEnabled.value != shouldEnableAds) {
            _isAdsEnabled.value = shouldEnableAds
            if (!shouldEnableAds) {
                clearPendingNonRewardedAds()
            } else if (wasDisabled && _isSdkInitialized.value) {
                preloadAds()
            }
        }

        adFreeTickRunnable?.let { mainHandler.removeCallbacks(it) }
        adFreeTickRunnable = null
        if (isAdFreeActive) {
            val delayMs = (adFreeUntil - now).coerceAtMost(30_000L).coerceAtLeast(1_000L)
            val tick = Runnable { refreshAdFreeStatus() }
            adFreeTickRunnable = tick
            mainHandler.postDelayed(tick, delayMs)
        }
        return isAdFreeActive
    }

    fun grantAdFreePass(durationMs: Long = REWARDED_AD_FREE_DURATION_MS) {
        val currentUntil = prefs.getLong(KEY_AD_FREE_UNTIL, 0L).coerceAtLeast(System.currentTimeMillis())
        val newUntil = currentUntil + durationMs
        prefs.edit().putLong(KEY_AD_FREE_UNTIL, newUntil).apply()
        refreshAdFreeStatus()
        Log.d(TAG, "Granted Ad-Free Pass until $newUntil")
    }

    private fun isWithinExpiration(loadTimeMs: Long): Boolean {
        if (loadTimeMs <= 0L) return false
        val ageMs = Date().time - loadTimeMs
        val maxAgeMs = AD_EXPIRATION_HOURS * 60 * 60 * 1000L
        return ageMs < maxAgeMs
    }

    private fun isActivityUsable(activity: Activity?): Boolean {
        return activity != null && !activity.isFinishing && !activity.isDestroyed
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun scheduleRetry(
        attempt: Int,
        previousRunnable: Runnable?,
        setRunnable: (Runnable?) -> Unit,
        onRetry: () -> Unit
    ): Int {
        previousRunnable?.let { mainHandler.removeCallbacks(it) }
        if (attempt >= MAX_RETRY_ATTEMPTS) {
            setRunnable(null)
            return attempt
        }
        val delayMs = RETRY_DELAYS_MS[attempt.coerceIn(0, RETRY_DELAYS_MS.lastIndex)]
        val nextRunnable = Runnable {
            setRunnable(null)
            onRetry()
        }
        setRunnable(nextRunnable)
        mainHandler.postDelayed(nextRunnable, delayMs)
        return attempt + 1
    }

    // =========================================================================
    // Interstitial Ad Logic
    // =========================================================================

    fun isInterstitialAvailable(): Boolean {
        return interstitialAd != null && isWithinExpiration(interstitialLoadTime)
    }

    fun loadInterstitial(resetRetry: Boolean = false) {
        runOnMain {
            refreshAdFreeStatus()
            if (resetRetry) {
                interstitialRetryAttempt = 0
                interstitialRetryRunnable?.let { mainHandler.removeCallbacks(it) }
                interstitialRetryRunnable = null
            }
            if (!_isSdkInitialized.value || !_isAdsEnabled.value || isInterstitialAvailable() || isInterstitialLoading) {
                return@runOnMain
            }

            interstitialAd = null
            isInterstitialLoading = true
            val adRequest = AdRequest.Builder().build()

            InterstitialAd.load(
                application,
                INTERSTITIAL_AD_UNIT_ID,
                adRequest,
                object : InterstitialAdLoadCallback() {
                    override fun onAdLoaded(ad: InterstitialAd) {
                        interstitialAd = ad
                        interstitialLoadTime = Date().time
                        isInterstitialLoading = false
                        interstitialRetryAttempt = 0
                        interstitialRetryRunnable?.let { mainHandler.removeCallbacks(it) }
                        interstitialRetryRunnable = null
                        Log.d(TAG, "Interstitial loaded successfully")
                    }

                    override fun onAdFailedToLoad(loadAdError: LoadAdError) {
                        interstitialAd = null
                        isInterstitialLoading = false
                        Log.w(TAG, "Interstitial failed to load: ${loadAdError.message} (code ${loadAdError.code}, domain ${loadAdError.domain})")
                        if (_isAdsEnabled.value) {
                            interstitialRetryAttempt = scheduleRetry(
                                attempt = interstitialRetryAttempt,
                                previousRunnable = interstitialRetryRunnable,
                                setRunnable = { interstitialRetryRunnable = it },
                                onRetry = { loadInterstitial(resetRetry = false) }
                            )
                        }
                    }
                }
            )
        }
    }

    fun recordScanAction() {
        scanCountSinceLastAd++
        if (!isInterstitialAvailable() && !isInterstitialLoading) {
            loadInterstitial(resetRetry = true)
        }
    }

    fun canShowInterstitial(): Boolean {
        refreshAdFreeStatus()
        if (!_isAdsEnabled.value || isShowingAd) return false
        val now = System.currentTimeMillis()
        val gracePassed = (now - appLaunchTime) >= MIN_LAUNCH_GRACE_MS
        val intervalPassed = (now - lastInterstitialShownTime) >= MIN_INTERSTITIAL_INTERVAL_MS
        val enoughActions = scanCountSinceLastAd >= 1
        return gracePassed && intervalPassed && enoughActions && isInterstitialAvailable()
    }

    fun showInterstitial(
        activity: Activity?,
        force: Boolean = false,
        onDismissed: () -> Unit = {}
    ) {
        runOnMain {
            refreshAdFreeStatus()
            val targetActivity = activity ?: currentActivity

            if (!_isAdsEnabled.value || !isActivityUsable(targetActivity) || isShowingAd) {
                onDismissed()
                return@runOnMain
            }

            val ad = interstitialAd
            val isEligible = (force && isInterstitialAvailable()) || canShowInterstitial()

            if (ad != null && isEligible) {
                isShowingAd = true
                ad.fullScreenContentCallback = object : FullScreenContentCallback() {
                    override fun onAdShowedFullScreenContent() {
                        isShowingAd = true
                        Log.d(TAG, "Interstitial showed full screen")
                    }

                    override fun onAdDismissedFullScreenContent() {
                        Log.d(TAG, "Interstitial dismissed")
                        isShowingAd = false
                        interstitialAd = null
                        lastInterstitialShownTime = System.currentTimeMillis()
                        scanCountSinceLastAd = 0
                        loadInterstitial(resetRetry = true)
                        onDismissed()
                    }

                    override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                        Log.w(TAG, "Interstitial failed to show: ${adError.message} (code ${adError.code})")
                        isShowingAd = false
                        interstitialAd = null
                        loadInterstitial(resetRetry = true)
                        onDismissed()
                    }
                }
                try {
                    ad.show(targetActivity!!)
                } catch (e: Exception) {
                    Log.e(TAG, "Error showing Interstitial", e)
                    isShowingAd = false
                    interstitialAd = null
                    loadInterstitial(resetRetry = true)
                    onDismissed()
                }
            } else {
                if (!isInterstitialAvailable() && !isInterstitialLoading) {
                    loadInterstitial(resetRetry = false)
                }
                onDismissed()
            }
        }
    }

    // =========================================================================
    // App Open Ad Logic
    // =========================================================================

    fun loadAppOpenAd(resetRetry: Boolean = false) {
        runOnMain {
            refreshAdFreeStatus()
            if (resetRetry) {
                appOpenRetryAttempt = 0
                appOpenRetryRunnable?.let { mainHandler.removeCallbacks(it) }
                appOpenRetryRunnable = null
            }
            if (!_isSdkInitialized.value || !_isAdsEnabled.value || isAppOpenAdAvailable() || isAppOpenLoading) {
                return@runOnMain
            }

            appOpenAd = null
            isAppOpenLoading = true
            val adRequest = AdRequest.Builder().build()

            AppOpenAd.load(
                application,
                APP_OPEN_AD_UNIT_ID,
                adRequest,
                object : AppOpenAd.AppOpenAdLoadCallback() {
                    override fun onAdLoaded(ad: AppOpenAd) {
                        appOpenAd = ad
                        appOpenLoadTime = Date().time
                        isAppOpenLoading = false
                        appOpenRetryAttempt = 0
                        appOpenRetryRunnable?.let { mainHandler.removeCallbacks(it) }
                        appOpenRetryRunnable = null
                        Log.d(TAG, "App Open Ad loaded successfully")

                        // If this finished loading cleanly right after cold launch while still on Home, show once
                        val withinColdWindow = (System.currentTimeMillis() - appLaunchTime) <= COLD_START_APP_OPEN_WINDOW_MS
                        if (!hasAttemptedColdStartAppOpen && backgroundTimestamp == 0L && withinColdWindow) {
                            hasAttemptedColdStartAppOpen = true
                            currentActivity?.let { showAppOpenAdIfAvailable(it) }
                        }
                    }

                    override fun onAdFailedToLoad(loadAdError: LoadAdError) {
                        appOpenAd = null
                        isAppOpenLoading = false
                        Log.w(TAG, "App Open Ad failed to load: ${loadAdError.message} (code ${loadAdError.code}, domain ${loadAdError.domain})")
                        if (_isAdsEnabled.value) {
                            appOpenRetryAttempt = scheduleRetry(
                                attempt = appOpenRetryAttempt,
                                previousRunnable = appOpenRetryRunnable,
                                setRunnable = { appOpenRetryRunnable = it },
                                onRetry = { loadAppOpenAd(resetRetry = false) }
                            )
                        }
                    }
                }
            )
        }
    }

    fun isAppOpenAdAvailable(): Boolean {
        return appOpenAd != null && isWithinExpiration(appOpenLoadTime)
    }

    fun showAppOpenAdIfAvailable(activity: Activity?) {
        runOnMain {
            refreshAdFreeStatus()
            val targetActivity = activity ?: currentActivity
            if (!isActivityUsable(targetActivity)) return@runOnMain

            if (!_isAdsEnabled.value || isShowingAd || isScannerActive) {
                Log.d(TAG, "App Open Ad suppressed (disabled/showing/scanner active)")
                return@runOnMain
            }

            val now = System.currentTimeMillis()
            if (now < suppressAppOpenUntil) {
                Log.d(TAG, "App Open Ad suppressed for external intent return")
                suppressAppOpenUntil = 0L
                return@runOnMain
            }

            if (lastAppOpenShownTime > 0L && now - lastAppOpenShownTime < MIN_APP_OPEN_INTERVAL_MS) {
                Log.d(TAG, "App Open Ad suppressed: interval cooldown active")
                return@runOnMain
            }

            if (!isAppOpenAdAvailable()) {
                loadAppOpenAd(resetRetry = false)
                return@runOnMain
            }

            val ad = appOpenAd ?: return@runOnMain
            isShowingAd = true
            hasAttemptedColdStartAppOpen = true
            ad.fullScreenContentCallback = object : FullScreenContentCallback() {
                override fun onAdShowedFullScreenContent() {
                    isShowingAd = true
                    Log.d(TAG, "App Open Ad showed full screen")
                }

                override fun onAdDismissedFullScreenContent() {
                    Log.d(TAG, "App Open Ad dismissed")
                    isShowingAd = false
                    appOpenAd = null
                    lastAppOpenShownTime = System.currentTimeMillis()
                    loadAppOpenAd(resetRetry = true)
                }

                override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                    Log.w(TAG, "App Open Ad failed to show: ${adError.message} (code ${adError.code})")
                    isShowingAd = false
                    appOpenAd = null
                    loadAppOpenAd(resetRetry = true)
                }
            }
            try {
                ad.show(targetActivity!!)
            } catch (e: Exception) {
                Log.e(TAG, "Error showing App Open Ad", e)
                isShowingAd = false
                appOpenAd = null
                loadAppOpenAd(resetRetry = true)
            }
        }
    }

    // =========================================================================
    // Rewarded Ad Logic (User-Initiated Ad-Free Pass)
    // =========================================================================

    fun isRewardedAdAvailable(): Boolean {
        return rewardedAd != null && isWithinExpiration(rewardedLoadTime)
    }

    private fun hasNetworkConnection(): Boolean {
        return runCatching {
            val cm = application.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(true)
    }

    private fun clearPendingRewardedRequest() {
        pendingRewardedTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRewardedTimeoutRunnable = null
        pendingRewardedRequest = null
    }

    fun loadRewardedAd(resetRetry: Boolean = false) {
        runOnMain {
            if (resetRetry) {
                rewardedRetryAttempt = 0
                rewardedRetryRunnable?.let { mainHandler.removeCallbacks(it) }
                rewardedRetryRunnable = null
            }
            if (isRewardedAdAvailable() || _isRewardedAdLoading.value) {
                _isRewardedAdReady.value = isRewardedAdAvailable()
                return@runOnMain
            }
            if (!_isSdkInitialized.value) return@runOnMain

            rewardedAd = null
            _isRewardedAdReady.value = false
            _isRewardedAdLoading.value = true
            val adRequest = AdRequest.Builder().build()

            RewardedAd.load(
                application,
                REWARDED_AD_UNIT_ID,
                adRequest,
                object : RewardedAdLoadCallback() {
                    override fun onAdLoaded(ad: RewardedAd) {
                        rewardedAd = ad
                        rewardedLoadTime = Date().time
                        _isRewardedAdLoading.value = false
                        _isRewardedAdReady.value = true
                        rewardedRetryAttempt = 0
                        lastRewardedErrorMessage = null
                        rewardedRetryRunnable?.let { mainHandler.removeCallbacks(it) }
                        rewardedRetryRunnable = null
                        Log.d(TAG, "Rewarded Ad loaded successfully")

                        val pending = pendingRewardedRequest
                        if (pending != null) {
                            clearPendingRewardedRequest()
                            val act = pending.activityRef.get()
                            if (isActivityUsable(act)) {
                                showRewardedAd(
                                    activity = act,
                                    onRewardEarned = pending.onRewardEarned,
                                    onDismissed = pending.onDismissed,
                                    onUnavailable = pending.onUnavailable
                                )
                            }
                        }
                    }

                    override fun onAdFailedToLoad(loadAdError: LoadAdError) {
                        rewardedAd = null
                        _isRewardedAdLoading.value = false
                        _isRewardedAdReady.value = false
                        val errorMsg = when (loadAdError.code) {
                            AdRequest.ERROR_CODE_NETWORK_ERROR ->
                                "No internet connection for reward video. Check network and try again."
                            AdRequest.ERROR_CODE_NO_FILL ->
                                "AdMob currently has no reward video fill for this app. Try again shortly."
                            else ->
                                "Reward video temporarily unavailable (code ${loadAdError.code}). Try again shortly."
                        }
                        lastRewardedErrorMessage = errorMsg
                        Log.w(TAG, "Rewarded Ad failed to load: ${loadAdError.message} (code ${loadAdError.code}, domain ${loadAdError.domain})")

                        val pending = pendingRewardedRequest
                        if (pending != null) {
                            clearPendingRewardedRequest()
                            pending.onUnavailable(errorMsg)
                        }

                        rewardedRetryAttempt = scheduleRetry(
                            attempt = rewardedRetryAttempt,
                            previousRunnable = rewardedRetryRunnable,
                            setRunnable = { rewardedRetryRunnable = it },
                            onRetry = { loadRewardedAd(resetRetry = false) }
                        )
                    }
                }
            )
        }
    }

    fun showRewardedAd(
        activity: Activity?,
        onRewardEarned: () -> Unit,
        onDismissed: (rewarded: Boolean) -> Unit = {},
        onUnavailable: (String) -> Unit = {}
    ) {
        runOnMain {
            val targetActivity = activity ?: currentActivity
            if (!isActivityUsable(targetActivity)) {
                onUnavailable("Unable to display reward video right now.")
                return@runOnMain
            }

            if (isShowingAd) {
                onUnavailable("Another ad is currently active.")
                return@runOnMain
            }

            if (!isRewardedAdAvailable()) {
                if (!hasNetworkConnection()) {
                    onUnavailable("No internet connection. Connect to Wi-Fi or mobile data and try again.")
                    return@runOnMain
                }

                // Queue automatic display as soon as the active/new load completes
                clearPendingRewardedRequest()
                pendingRewardedRequest = PendingRewardedRequest(
                    activityRef = WeakReference(targetActivity!!),
                    onRewardEarned = onRewardEarned,
                    onDismissed = onDismissed,
                    onUnavailable = onUnavailable
                )
                val timeoutRunnable = Runnable {
                    val timedOut = pendingRewardedRequest
                    if (timedOut != null) {
                        clearPendingRewardedRequest()
                        val msg = lastRewardedErrorMessage
                            ?: "Reward video took too long to load. Please try again in a moment."
                        timedOut.onUnavailable(msg)
                    }
                }
                pendingRewardedTimeoutRunnable = timeoutRunnable
                mainHandler.postDelayed(timeoutRunnable, 12_000L)

                loadRewardedAd(resetRetry = true)
                return@runOnMain
            }

            val ad = rewardedAd ?: run {
                loadRewardedAd(resetRetry = true)
                onUnavailable("Loading reward video, please try again in a moment.")
                return@runOnMain
            }

            clearPendingRewardedRequest()

            var rewardGranted = false
            isShowingAd = true
            ad.fullScreenContentCallback = object : FullScreenContentCallback() {
                override fun onAdShowedFullScreenContent() {
                    isShowingAd = true
                    Log.d(TAG, "Rewarded Ad showed full screen")
                }

                override fun onAdDismissedFullScreenContent() {
                    Log.d(TAG, "Rewarded Ad dismissed (rewardGranted=$rewardGranted)")
                    isShowingAd = false
                    rewardedAd = null
                    _isRewardedAdReady.value = false
                    loadRewardedAd(resetRetry = true)
                    onDismissed(rewardGranted)
                }

                override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                    Log.w(TAG, "Rewarded Ad failed to show: ${adError.message} (code ${adError.code})")
                    isShowingAd = false
                    rewardedAd = null
                    _isRewardedAdReady.value = false
                    loadRewardedAd(resetRetry = true)
                    onUnavailable("Reward video could not be displayed right now.")
                }
            }

            try {
                ad.show(targetActivity!!) { rewardItem ->
                    Log.d(TAG, "User earned reward: ${rewardItem.amount} ${rewardItem.type}")
                    rewardGranted = true
                    grantAdFreePass()
                    onRewardEarned()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error showing Rewarded Ad", e)
                isShowingAd = false
                rewardedAd = null
                _isRewardedAdReady.value = false
                loadRewardedAd(resetRetry = true)
                onUnavailable("Reward video unavailable right now.")
            }
        }
    }

    // =========================================================================
    // Process & Activity Lifecycle Callbacks
    // =========================================================================

    override fun onStart(owner: LifecycleOwner) {
        super.onStart(owner)
        refreshAdFreeStatus()
        val now = System.currentTimeMillis()
        val timeInBackground = if (backgroundTimestamp > 0L) now - backgroundTimestamp else 0L

        Log.d(TAG, "App foregrounded (timeInBackground=${timeInBackground}ms)")

        val isWarmResume = backgroundTimestamp > 0L && timeInBackground >= MIN_BACKGROUND_TIME_FOR_APP_OPEN_MS
        val isImmediateColdStart = backgroundTimestamp == 0L && (now - appLaunchTime) < COLD_START_APP_OPEN_WINDOW_MS

        if (isWarmResume || isImmediateColdStart) {
            currentActivity?.let { activity ->
                showAppOpenAdIfAvailable(activity)
            }
        }

        // Reset retry counters and keep ads preloaded when returning to foreground
        if (_isSdkInitialized.value) {
            loadRewardedAd(resetRetry = true)
            if (_isAdsEnabled.value) {
                loadInterstitial(resetRetry = true)
                loadAppOpenAd(resetRetry = true)
            }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        super.onStop(owner)
        backgroundTimestamp = System.currentTimeMillis()
        Log.d(TAG, "App moved to background")
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}

    override fun onActivityStarted(activity: Activity) {
        if (!isShowingAd) {
            currentActivity = activity
        }
    }

    override fun onActivityResumed(activity: Activity) {
        if (!isShowingAd) {
            currentActivity = activity
        }
        refreshAdFreeStatus()
    }

    override fun onActivityPaused(activity: Activity) {}

    override fun onActivityStopped(activity: Activity) {}

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

    override fun onActivityDestroyed(activity: Activity) {
        if (currentActivity === activity) {
            currentActivity = null
        }
        if (pendingRewardedRequest?.activityRef?.get() === activity) {
            clearPendingRewardedRequest()
        }
    }
}
