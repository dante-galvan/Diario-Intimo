package com.secretdiarywithlock.app.ui.ads

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.google.android.libraries.ads.mobile.sdk.common.AdLoadCallback
import com.google.android.libraries.ads.mobile.sdk.common.AdRequest
import com.google.android.libraries.ads.mobile.sdk.common.FullScreenContentError
import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError
import com.google.android.libraries.ads.mobile.sdk.interstitial.InterstitialAd
import com.google.android.libraries.ads.mobile.sdk.interstitial.InterstitialAdEventCallback
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The only owner of the interstitial lifecycle in the app.
 *
 * Policy implemented here (and nowhere else):
 *
 * - One global cooldown of [MIN_INTERVAL_BETWEEN_ADS_MS] measured with
 *   [SystemClock.elapsedRealtime] and kept only in memory.
 * - A [SESSION_GRACE_MS] grace period from the first moment the manager is
 *   used in the process (the first unlock, because ads are not initialized
 *   while the diary is locked).
 * - Never two interstitials at once, and never one right after another
 *   ([isShowing] + the cooldown are the single source of truth).
 * - Silent preloading with a single in-flight request ([isLoading]).
 * - The activity is only used for `show()`; it is never stored.
 * - Any failed/unavailable state simply lets the caller continue.
 *
 * IMPORTANT: there is currently **no call site** for [showIfAllowed]. Neither
 * autosave (the user is still writing) nor sharing (a system chooser and
 * another app are involved) is a safe enough transition for this diary, so the
 * app deliberately does not display interstitials. The method exists as the
 * single, fully guarded entry point should a genuinely safe transition be
 * added in the future; it must never be called from counters, timers, gestures
 * or screen entry/exit.
 *
 * A caller of [showIfAllowed] is also responsible for ensuring no dialog,
 * bottom sheet or system picker is open at that moment. The app has no such
 * transition today, which is why the safe default is to show nothing.
 */
object InterstitialAdManager {
    private const val TAG = "AdMob"

    /** Minimum time between two visible interstitials, app-wide. */
    private const val MIN_INTERVAL_BETWEEN_ADS_MS = 120_000L

    /** No interstitial is shown during the first minute of a diary session. */
    private const val SESSION_GRACE_MS = 60_000L

    /** Set once, when the manager is first used (first unlocked Home). */
    private val sessionStartedAt = SystemClock.elapsedRealtime()

    private val mainHandler = Handler(Looper.getMainLooper())

    /** The single loaded ad, or null. */
    private val loadedAd = AtomicReference<InterstitialAd?>(null)

    /** One in-flight load at most. */
    private val isLoading = AtomicBoolean(false)

    /** One initial preload attempt per process; later shows manage their own. */
    private val preloadAttempted = AtomicBoolean(false)

    /** Owns the fullscreen slot; never two ads on screen. */
    private val isShowing = AtomicBoolean(false)

    /** `elapsedRealtime()` of the last visible interstitial, or 0. */
    @Volatile
    private var lastShownAt = 0L

    /**
     * Starts the silent preload. Called once from the navigation graph when the
     * unlocked Home is on screen and the SDK is ready. Safe to call again: an
     * already loaded/in-flight ad is skipped.
     */
    fun startPreloading() {
        if (!preloadAttempted.compareAndSet(false, true)) return
        preload()
    }

    private fun preload() {
        if (!AdMobConfig.ADS_ENABLED) return
        if (loadedAd.get() != null) return
        if (isShowing.get()) return
        if (!isLoading.compareAndSet(false, true)) return

        val request = try {
            AdRequest.Builder(AdMobConfig.interstitialAdUnitId).build()
        } catch (t: Throwable) {
            isLoading.set(false)
            Log.w(TAG, "Could not build the interstitial request", t)
            return
        }

        try {
            InterstitialAd.load(request, object : AdLoadCallback<InterstitialAd> {
                override fun onAdLoaded(ad: InterstitialAd) {
                    isLoading.set(false)
                    if (!AdMobConfig.ADS_ENABLED || isShowing.get()) {
                        runCatching { ad.destroy() }
                        return
                    }
                    if (!loadedAd.compareAndSet(null, ad)) {
                        runCatching { ad.destroy() }
                    }
                }

                override fun onAdFailedToLoad(adError: LoadAdError) {
                    isLoading.set(false)
                    // No retry loop: a failed load must never spin or delay the
                    // diary. The next explicit startPreloading() may try again.
                    Log.d(TAG, "Interstitial preload failed: ${adError.message}")
                }
            })
        } catch (t: Throwable) {
            isLoading.set(false)
            Log.w(TAG, "Interstitial preload crashed", t)
        }
    }

    /**
     * The only place allowed to display an interstitial. Call it only from a
     * stable, non-sensitive transition, after the user's task is fully done.
     *
     * Every guard below fails closed: if anything is uncertain, the ad is not
     * shown and [onFinished] runs immediately so navigation is never delayed.
     * [onFinished] is invoked exactly once, on the main thread, whether the ad
     * was shown and dismissed or not shown at all.
     */
    fun showIfAllowed(activity: Activity?, onFinished: () -> Unit) {
        if (activity == null) {
            mainHandler.post(onFinished)
            return
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { showIfAllowed(activity, onFinished) }
            return
        }
        if (!AdMobConfig.ADS_ENABLED ||
            activity.isFinishing ||
            activity.isDestroyed ||
            !isForeground(activity)
        ) {
            onFinished()
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (now - sessionStartedAt < SESSION_GRACE_MS) {
            Log.d(TAG, "Session grace period still active")
            onFinished()
            return
        }
        if (now - lastShownAt < MIN_INTERVAL_BETWEEN_ADS_MS) {
            Log.d(TAG, "Global interstitial cooldown still active")
            onFinished()
            return
        }
        if (!isShowing.compareAndSet(false, true)) {
            onFinished()
            return
        }

        val ad = loadedAd.getAndSet(null)
        if (ad == null) {
            // Nothing was ready: release the slot and continue immediately.
            isShowing.set(false)
            preload()
            onFinished()
            return
        }

        val finished = AtomicBoolean(false)
        fun finish() {
            isShowing.set(false)
            runCatching { ad.destroy() }
            // Keep the next one warm without ever showing it.
            preload()
            if (finished.compareAndSet(false, true)) mainHandler.post(onFinished)
        }

        ad.adEventCallback = object : InterstitialAdEventCallback {
            override fun onAdShowedFullScreenContent() {
                lastShownAt = SystemClock.elapsedRealtime()
                Log.d(TAG, "Interstitial shown")
            }

            override fun onAdDismissedFullScreenContent() {
                Log.d(TAG, "Interstitial dismissed")
                finish()
            }

            override fun onAdFailedToShowFullScreenContent(fullScreenContentError: FullScreenContentError) {
                Log.w(TAG, "Interstitial failed to show: ${fullScreenContentError.message}")
                finish()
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
            finish()
        }
    }

    private fun isForeground(activity: Activity): Boolean {
        val lifecycle = (activity as? LifecycleOwner)?.lifecycle ?: return false
        return lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }
}
