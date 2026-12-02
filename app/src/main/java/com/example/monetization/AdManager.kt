package com.example.monetization

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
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
        const val AD_EXPIRATION_HOURS = 4L
        const val REWARDED_AD_FREE_DURATION_MS = 30 * 60 * 1000L // 30 minutes
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy {
        application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private var isProOverride = false
    private val appLaunchTime = System.currentTimeMillis()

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

    // Interstitial state
    private var interstitialAd: InterstitialAd? = null
    private var isInterstitialLoading = false
    private var interstitialLoadTime = 0L
    private var lastInterstitialShownTime = 0L
    private var scanCountSinceLastAd = 0

    // App Open state
    private var appOpenAd: AppOpenAd? = null
    private var isAppOpenLoading = false
    private var appOpenLoadTime = 0L
    private var lastAppOpenShownTime = 0L

    // Rewarded state
    private var rewardedAd: RewardedAd? = null
    private var rewardedLoadTime = 0L

    init {
        refreshAdFreeStatus()
        application.registerActivityLifecycleCallbacks(this)
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
        initializeMobileAds()
    }

    private fun initializeMobileAds() {
        try {
            MobileAds.initialize(application) { initStatus ->
                Log.d(TAG, "AdMob MobileAds initialized: $initStatus")
                preloadAds()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize AdMob MobileAds", e)
        }
    }

    fun preloadAds() {
        refreshAdFreeStatus()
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
            interstitialAd = null
            appOpenAd = null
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

    /**
     * Refreshes temporary Ad-Free Pass state from persisted timestamp.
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
        if (_isAdsEnabled.value != shouldEnableAds) {
            _isAdsEnabled.value = shouldEnableAds
            if (!shouldEnableAds) {
                interstitialAd = null
                appOpenAd = null
            }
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

    // =========================================================================
    // Interstitial Ad Logic
    // =========================================================================

    fun isInterstitialAvailable(): Boolean {
        return interstitialAd != null && isWithinExpiration(interstitialLoadTime)
    }

    fun loadInterstitial() {
        runOnMain {
            refreshAdFreeStatus()
            if (!_isAdsEnabled.value || isInterstitialAvailable() || isInterstitialLoading) return@runOnMain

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
                        Log.d(TAG, "Interstitial loaded successfully")
                    }

                    override fun onAdFailedToLoad(loadAdError: LoadAdError) {
                        interstitialAd = null
                        isInterstitialLoading = false
                        Log.w(TAG, "Interstitial failed to load: ${loadAdError.message} (code ${loadAdError.code})")
                    }
                }
            )
        }
    }

    fun recordScanAction() {
        scanCountSinceLastAd++
        if (!isInterstitialAvailable() && !isInterstitialLoading) {
            loadInterstitial()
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
                        loadInterstitial()
                        onDismissed()
                    }

                    override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                        Log.w(TAG, "Interstitial failed to show: ${adError.message}")
                        isShowingAd = false
                        interstitialAd = null
                        loadInterstitial()
                        onDismissed()
                    }
                }
                try {
                    ad.show(targetActivity!!)
                } catch (e: Exception) {
                    Log.e(TAG, "Error showing Interstitial", e)
                    isShowingAd = false
                    interstitialAd = null
                    loadInterstitial()
                    onDismissed()
                }
            } else {
                if (!isInterstitialAvailable() && !isInterstitialLoading) {
                    loadInterstitial()
                }
                onDismissed()
            }
        }
    }

    // =========================================================================
    // App Open Ad Logic
    // =========================================================================

    fun loadAppOpenAd() {
        runOnMain {
            refreshAdFreeStatus()
            if (!_isAdsEnabled.value || isAppOpenAdAvailable() || isAppOpenLoading) return@runOnMain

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
                        Log.d(TAG, "App Open Ad loaded successfully")
                    }

                    override fun onAdFailedToLoad(loadAdError: LoadAdError) {
                        appOpenAd = null
                        isAppOpenLoading = false
                        Log.w(TAG, "App Open Ad failed to load: ${loadAdError.message} (code ${loadAdError.code})")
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

            if (now - lastAppOpenShownTime < MIN_APP_OPEN_INTERVAL_MS) {
                Log.d(TAG, "App Open Ad suppressed: interval cooldown active")
                return@runOnMain
            }

            if (!isAppOpenAdAvailable()) {
                loadAppOpenAd()
                return@runOnMain
            }

            val ad = appOpenAd ?: return@runOnMain
            isShowingAd = true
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
                    loadAppOpenAd()
                }

                override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                    Log.w(TAG, "App Open Ad failed to show: ${adError.message}")
                    isShowingAd = false
                    appOpenAd = null
                    loadAppOpenAd()
                }
            }
            try {
                ad.show(targetActivity!!)
            } catch (e: Exception) {
                Log.e(TAG, "Error showing App Open Ad", e)
                isShowingAd = false
                appOpenAd = null
                loadAppOpenAd()
            }
        }
    }

    // =========================================================================
    // Rewarded Ad Logic (User-Initiated Ad-Free Pass)
    // =========================================================================

    fun isRewardedAdAvailable(): Boolean {
        return rewardedAd != null && isWithinExpiration(rewardedLoadTime)
    }

    fun loadRewardedAd() {
        runOnMain {
            if (isRewardedAdAvailable() || _isRewardedAdLoading.value) {
                _isRewardedAdReady.value = isRewardedAdAvailable()
                return@runOnMain
            }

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
                        Log.d(TAG, "Rewarded Ad loaded successfully")
                    }

                    override fun onAdFailedToLoad(loadAdError: LoadAdError) {
                        rewardedAd = null
                        _isRewardedAdLoading.value = false
                        _isRewardedAdReady.value = false
                        Log.w(TAG, "Rewarded Ad failed to load: ${loadAdError.message} (code ${loadAdError.code})")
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
                loadRewardedAd()
                onUnavailable("Loading reward video, please try again in a moment.")
                return@runOnMain
            }

            val ad = rewardedAd ?: run {
                loadRewardedAd()
                onUnavailable("Loading reward video, please try again in a moment.")
                return@runOnMain
            }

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
                    loadRewardedAd()
                    onDismissed(rewardGranted)
                }

                override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                    Log.w(TAG, "Rewarded Ad failed to show: ${adError.message}")
                    isShowingAd = false
                    rewardedAd = null
                    _isRewardedAdReady.value = false
                    loadRewardedAd()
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
                loadRewardedAd()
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
        val isImmediateColdStart = backgroundTimestamp == 0L && (now - appLaunchTime) < 3_000L

        if (isWarmResume || isImmediateColdStart) {
            currentActivity?.let { activity ->
                showAppOpenAdIfAvailable(activity)
            }
        }

        // Keep ads preloaded when returning to foreground
        preloadAds()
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
    }
}
