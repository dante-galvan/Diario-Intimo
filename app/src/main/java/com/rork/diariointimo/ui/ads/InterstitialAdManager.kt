package com.rork.diariointimo.ui.ads

import android.app.Activity
import android.os.SystemClock
import android.util.Log
import com.google.android.libraries.ads.mobile.sdk.common.AdRequest
import com.google.android.libraries.ads.mobile.sdk.common.FullScreenContentError
import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError
import com.google.android.libraries.ads.mobile.sdk.common.PreloadCallback
import com.google.android.libraries.ads.mobile.sdk.common.PreloadConfiguration
import com.google.android.libraries.ads.mobile.sdk.common.ResponseInfo
import com.google.android.libraries.ads.mobile.sdk.interstitial.InterstitialAdEventCallback
import com.google.android.libraries.ads.mobile.sdk.interstitial.InterstitialAdPreloader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single, centralized owner of the interstitial lifecycle:
 * precarga (GMA Next-Gen `InterstitialAdPreloader`), the every-3-actions
 * counter and the showing rules.
 *
 * Only natural, non sensitive transitions of the unlocked diary should call
 * [onRelevantAction]. Locking, passwords, recovery, biometrics, typing and ad
 * interaction itself are never counted.
 *
 * The counter behaves exactly like:
 * ```
 * action 1 → nothing
 * action 2 → nothing
 * action 3 → try to show an interstitial, then reset to 0
 * action 4 → nothing
 * action 5 → nothing
 * action 6 → try to show an interstitial, then reset to 0
 * ```
 * The attempt always resets the counter, whether or not an ad was available,
 * so the cadence stays coherent and the user is never interrupted twice in a
 * row while an ad is missing.
 */
object InterstitialAdManager {
    private const val TAG = "AdMob"

    /** Relevant actions required before an interstitial is attempted. */
    private const val ACTIONS_PER_INTERSTITIAL = 3

    /** Never place one interstitial immediately after another. */
    private const val MIN_INTERVAL_BETWEEN_ADS_MS = 30_000L

    /** Google recommends a preload buffer of two interstitials. */
    private const val PRELOAD_BUFFER_SIZE = 2

    private val counterLock = Any()
    private var actionCount = 0

    /** Guarantees two intersticiales can never be on screen at the same time. */
    private val showing = AtomicBoolean(false)
    private val preloadStarted = AtomicBoolean(false)

    @Volatile
    private var lastShownAt = 0L

    /** Starts the official GMA Next-Gen preloading. Call it once, after init. */
    fun startPreloading() {
        if (!AdMobConfig.ADS_ENABLED) return
        if (!preloadStarted.compareAndSet(false, true)) return
        try {
            val preloadId = AdMobConfig.interstitialAdUnitId
            val adRequest = AdRequest.Builder(preloadId).build()
            val configuration = PreloadConfiguration(adRequest, PRELOAD_BUFFER_SIZE)
            val started = InterstitialAdPreloader.start(preloadId, configuration, preloadCallback)
            Log.d(TAG, "Interstitial preloading started: $started")
        } catch (t: Throwable) {
            // Preloading is best effort: the diary keeps working without it.
            preloadStarted.set(false)
            Log.e(TAG, "Interstitial preloading failed", t)
        }
    }

    /**
     * Registers one relevant user action and, when the every-3rd-action
     * threshold is reached, tries to show a preloaded interstitial.
     *
     * [onContinue] is invoked exactly once and always: immediately when the
     * threshold was not reached, when no ad is ready, or once the interstitial
     * has been dismissed or has failed to show. No action is ever blocked
     * waiting for an ad to load.
     */
    fun onRelevantAction(activity: Activity?, onContinue: () -> Unit) {
        if (!AdMobConfig.ADS_ENABLED || activity == null) {
            onContinue()
            return
        }
        if (activity.isFinishing || activity.isDestroyed) {
            // Never attach a fullscreen ad to a screen that is going away.
            onContinue()
            return
        }

        val thresholdReached = synchronized(counterLock) {
            actionCount += 1
            if (actionCount >= ACTIONS_PER_INTERSTITIAL) {
                actionCount = 0
                true
            } else {
                false
            }
        }
        if (!thresholdReached) {
            onContinue()
            return
        }
        if (showing.get()) {
            onContinue()
            return
        }
        if (SystemClock.elapsedRealtime() - lastShownAt < MIN_INTERVAL_BETWEEN_ADS_MS) {
            onContinue()
            return
        }

        val ad = try {
            InterstitialAdPreloader.pollAd(AdMobConfig.interstitialAdUnitId)
        } catch (t: Throwable) {
            Log.e(TAG, "Polling the interstitial failed", t)
            null
        }
        if (ad == null) {
            Log.d(TAG, "Interstitial not available, continuing without it")
            onContinue()
            return
        }
        if (!showing.compareAndSet(false, true)) {
            onContinue()
            return
        }

        val delivered = AtomicBoolean(false)
        fun release() {
            showing.set(false)
            lastShownAt = SystemClock.elapsedRealtime()
            if (delivered.compareAndSet(false, true)) {
                // GMA Next-Gen delivers ad callbacks on a background thread:
                // the pending navigation must hop back to the UI thread.
                activity.runOnUiThread { onContinue() }
            }
        }

        ad.adEventCallback = object : InterstitialAdEventCallback {
            override fun onAdShowedFullScreenContent() {
                Log.d(TAG, "Interstitial shown")
            }

            override fun onAdDismissedFullScreenContent() {
                Log.d(TAG, "Interstitial dismissed")
                release()
            }

            override fun onAdFailedToShowFullScreenContent(fullScreenContentError: FullScreenContentError) {
                Log.w(TAG, "Interstitial failed to show: ${fullScreenContentError.message}")
                release()
            }

            override fun onAdImpression() {
                Log.d(TAG, "Interstitial impression recorded")
            }

            override fun onAdClicked() {
                Log.d(TAG, "Interstitial clicked")
            }
        }

        try {
            ad.show(activity)
        } catch (t: Throwable) {
            Log.e(TAG, "Interstitial show() failed", t)
            release()
        }
    }

    private val preloadCallback = object : PreloadCallback {
        override fun onAdPreloaded(preloadId: String, responseInfo: ResponseInfo) {
            Log.d(TAG, "Interstitial preloaded: $preloadId")
        }

        override fun onAdsExhausted(preloadId: String) {
            Log.d(TAG, "Interstitial cache exhausted: $preloadId")
        }

        override fun onAdFailedToPreload(preloadId: String, adError: LoadAdError) {
            // The SDK retries by itself; nothing to do but stay quiet.
            Log.d(TAG, "Interstitial preload failed: ${adError.message}")
        }
    }
}
