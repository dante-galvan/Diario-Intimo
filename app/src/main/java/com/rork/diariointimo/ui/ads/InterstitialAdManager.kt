package com.rork.diariointimo.ui.ads

import android.app.Activity
import android.os.SystemClock
import android.util.Log
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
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
 * precarga (GMA Next-Gen `InterstitialAdPreloader`), both triggers and the
 * showing rules.
 *
 * Two independent triggers feed the same, single attempt path:
 *
 * ```
 * 1. every 3 relevant actions   → action 1 nothing, action 2 nothing,
 *                                 action 3 try to show (counter resets)
 * 2. every 2 minutes of active (foreground) use → try to show (cycle resets)
 * ```
 *
 * Whichever fires first enables an attempt; if both are met at the same time
 * only one interstitial is ever requested (one attempt path plus the
 * `showing` guard and the 30 s cooldown). After a successful show both the
 * counter and the 2-minute cycle restart from zero.
 *
 * Attempts only happen on natural transitions: [onRelevantAction] is the sole
 * entry point, and it never shows while the keyboard is open (the user is
 * writing) or while the activity is going away. Locking, passwords, recovery,
 * biometrics, typing and ad interaction itself are never counted.
 */
object InterstitialAdManager {
    private const val TAG = "AdMob"

    /** Relevant actions required before an interstitial is attempted. */
    private const val ACTIONS_PER_INTERSTITIAL = 3

    /** Foreground (active) use required before the time trigger fires. */
    private const val ACTIVE_USE_TRIGGER_MS = 2 * 60 * 1000L

    /** Never place one interstitial immediately after another. */
    private const val MIN_INTERVAL_BETWEEN_ADS_MS = 30_000L

    /** Google recommends a preload buffer of two interstitials. */
    private const val PRELOAD_BUFFER_SIZE = 2

    /**
     * Guards every piece of trigger state (action counter, active-use
     * timestamps and the bound lifecycle). One reentrant lock keeps the two
     * triggers coherent and makes it impossible for them to interleave.
     */
    private val stateLock = Any()

    private var actionCount = 0

    /** Foreground milliseconds accumulated in the current 2-minute cycle. */
    private var activeUseMs = 0L

    /** `elapsedRealtime()` of the last resume, or 0 while not resumed. */
    private var resumedAtMs = 0L
    private var appResumed = false
    private var boundLifecycle: Lifecycle? = null

    /** Guarantees two intersticiales can never be on screen at the same time. */
    private val showing = AtomicBoolean(false)
    private val preloadStarted = AtomicBoolean(false)

    @Volatile
    private var lastShownAt = 0L

    /**
     * The one and only observer that measures active use. There is deliberately
     * no ticker, coroutine or repeating timer: elapsed time is derived from
     * monotonic timestamps whenever it is needed, so returning from the
     * background can never create duplicate timers.
     */
    private val lifecycleObserver = LifecycleEventObserver { source, event ->
        when (event) {
            Lifecycle.Event.ON_RESUME -> synchronized(stateLock) {
                appResumed = true
                resumedAtMs = SystemClock.elapsedRealtime()
                Log.d(TAG, "Active-use timer resumed")
            }

            Lifecycle.Event.ON_PAUSE -> synchronized(stateLock) {
                accumulateLocked()
                appResumed = false
                Log.d(TAG, "Active-use timer paused at ${activeUseMs}ms")
            }

            Lifecycle.Event.ON_DESTROY -> synchronized(stateLock) {
                accumulateLocked()
                appResumed = false
                if (boundLifecycle === source.lifecycle) boundLifecycle = null
            }

            else -> Unit
        }
    }

    /**
     * Binds the single lifecycle observer used by the 2-minute trigger.
     * Idempotent for the same lifecycle and self-healing across activity
     * recreations: a new lifecycle simply replaces the previous one while the
     * time already accumulated in the current cycle is preserved.
     */
    fun bindLifecycle(lifecycle: Lifecycle) {
        if (!AdMobConfig.ADS_ENABLED) return
        synchronized(stateLock) {
            if (boundLifecycle === lifecycle) return
            accumulateLocked()
            appResumed = false
            boundLifecycle?.let { old -> old.removeObserver(lifecycleObserver) }
            boundLifecycle = lifecycle
            // LifecycleRegistry replays the events needed to reach the current
            // state, so an already resumed activity restarts the clock itself.
            lifecycle.addObserver(lifecycleObserver)
        }
    }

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
     * Registers one relevant user action taken on a natural transition and,
     * when either trigger is met, tries to show a preloaded interstitial.
     *
     * [onContinue] is invoked exactly once and always: immediately when
     * neither trigger fired, when the keyboard is open (the user is writing),
     * when no ad is ready, or once the interstitial has been dismissed or has
     * failed to show. No action is ever blocked waiting for an ad to load.
     *
     * When the keyboard is visible nothing is counted or consumed, so a
     * pending interstitial survives and is evaluated on the next safe
     * transition instead of interrupting a note.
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
        if (isKeyboardVisible(activity)) {
            // The diary is being written: keep both triggers pending and let
            // the user finish the note without an ad on top of the keyboard.
            Log.d(TAG, "Keyboard open, deferring the interstitial")
            onContinue()
            return
        }

        val actionTriggered = synchronized(stateLock) {
            actionCount += 1
            if (actionCount >= ACTIONS_PER_INTERSTITIAL) {
                actionCount = 0
                true
            } else {
                false
            }
        }
        val timeTriggered = consumeTimeTrigger()
        if (!actionTriggered && !timeTriggered) {
            onContinue()
            return
        }
        Log.d(TAG, "Interstitial trigger: actions=$actionTriggered time=$timeTriggered")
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
            // The triggers were already consumed, so a missing ad can never
            // turn into a retry loop: the next attempt needs 3 actions or
            // another 2 minutes of active use.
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
            // The interstitial was used: restart the counter and the cycle so
            // the next one needs 3 new actions or another 2 minutes.
            resetTriggers()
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

    /** Consumes the 2-minute trigger if the cycle is complete. */
    private fun consumeTimeTrigger(): Boolean {
        synchronized(stateLock) {
            val now = SystemClock.elapsedRealtime()
            val windowMs = if (resumedAtMs > 0L) (now - resumedAtMs).coerceAtLeast(0L) else 0L
            if (activeUseMs + windowMs < ACTIVE_USE_TRIGGER_MS) return false
            resetCycleLocked()
            return true
        }
    }

    /** Restarts both triggers: a fresh counter and a fresh 2-minute cycle. */
    private fun resetTriggers() {
        synchronized(stateLock) {
            actionCount = 0
            resetCycleLocked()
        }
    }

    private fun resetCycleLocked() {
        activeUseMs = 0L
        resumedAtMs = if (appResumed) SystemClock.elapsedRealtime() else 0L
    }

    private fun accumulateLocked() {
        val windowStart = resumedAtMs
        resumedAtMs = 0L
        if (windowStart <= 0L) return
        activeUseMs += (SystemClock.elapsedRealtime() - windowStart).coerceAtLeast(0L)
    }

    /** True only while the keyboard of an editing surface is on screen. */
    private fun isKeyboardVisible(activity: Activity): Boolean = try {
        val decorView = activity.window.decorView
        ViewCompat.getRootWindowInsets(decorView)
            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
    } catch (t: Throwable) {
        // Never let an insets problem block the diary's navigation.
        Log.w(TAG, "Could not read the keyboard insets", t)
        false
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
