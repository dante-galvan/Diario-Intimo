package com.secretdiarywithlock.app.ui.ads

import android.app.Activity
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.libraries.ads.mobile.sdk.common.AdRequest
import com.google.android.libraries.ads.mobile.sdk.common.FullScreenContentError
import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError
import com.google.android.libraries.ads.mobile.sdk.common.PreloadCallback
import com.google.android.libraries.ads.mobile.sdk.common.PreloadConfiguration
import com.google.android.libraries.ads.mobile.sdk.common.ResponseInfo
import com.google.android.libraries.ads.mobile.sdk.interstitial.InterstitialAdEventCallback
import com.google.android.libraries.ads.mobile.sdk.interstitial.InterstitialAdPreloader
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Single, centralized owner of the interstitial lifecycle: precarga (GMA
 * Next-Gen `InterstitialAdPreloader`), both independent triggers and the
 * showing rules. There is no second ad system anywhere in the app.
 *
 * Two independent triggers feed the same, single attempt path:
 *
 * ```
 * 1. 3 relevant actions   → action 1 nothing, action 2 nothing,
 *                           action 3 try to show
 * 2. 3 minutes in the editor (foreground use of the editor) → try to show
 * ```
 *
 * Rules that keep both triggers honest:
 *
 * - A requirement is only consumed when an interstitial is really shown.
 *   No preloaded ad, cooldown, or another ad already on screen leaves the
 *   requirement armed, so the next action/tick simply tries again.
 * - Only one fullscreen ad can exist at a time ([showingToken]) and two
 *   shows are never closer than [MIN_INTERVAL_BETWEEN_ADS_MS].
 * - The editor requirement is measured with one single ticker coroutine and
 *   monotonic timestamps; there is never more than one timer running.
 * - An interstitial may interrupt the writing: the attempt path deliberately
 *   has no keyboard/IME guard, so an ad can appear while the user is in the
 *   editor. When it is dismissed the editor stays exactly where it was.
 *
 * Locking, passwords, recovery, biometrics, typing, ad interaction itself and
 * the lock screen are never counted as relevant actions.
 */
object InterstitialAdManager {
    private const val TAG = "AdMob"

    /** Relevant actions required before the action trigger is met. */
    private const val ACTIONS_PER_INTERSTITIAL = 3

    /** Foreground time inside the editor required before the second trigger. */
    private const val EDITOR_TRIGGER_MS = 3 * 60 * 1000L

    /** How often the editor trigger re-checks while the requirement stays met. */
    private const val EDITOR_RETRY_MS = 30_000L

    /**
     * Never place one interstitial right after another. Measured from the
     * moment the previous interstitial was actually shown, and combined with
     * the requirement of 3 brand-new relevant actions (or a fresh 3-minute
     * editor cycle), it keeps the fullscreen ads well spaced in practice.
     */
    private const val MIN_INTERVAL_BETWEEN_ADS_MS = 5_000L

    /** Google recommends a preload buffer of two interstitials. */
    private const val PRELOAD_BUFFER_SIZE = 2

    /**
     * Guards every piece of trigger state (action counter, editor timestamps,
     * bound lifecycle). One reentrant lock keeps both triggers coherent and
     * makes it impossible for them to interleave.
     */
    private val stateLock = Any()

    private var actionCount = 0

    /** Editor milliseconds accumulated in the current 3-minute cycle. */
    private var editorActiveMs = 0L

    /** `elapsedRealtime()` of the moment the editor window opened, or 0. */
    private var editorWindowStart = 0L

    private var editorActive = false

    @Volatile
    private var appResumed = false

    private var boundLifecycle: Lifecycle? = null

    /** The activity the ticker may show on; never leaked past its destroy. */
    private var hostActivity: WeakReference<Activity>? = null

    /**
     * Guarantees two intersticiales can never be on screen at the same time.
     * Holds the token of the attempt that currently owns the fullscreen slot
     * and only that token may release it, so a late callback from a previous
     * ad can never unlock a newer one.
     */
    private val showingToken = AtomicReference<Any?>(null)

    private val preloadStarted = AtomicBoolean(false)

    /** Anchor of the minimum interval between two intersticiales. */
    @Volatile
    private var lastShownAt = 0L

    /**
     * The one and only ticker of the 3-minute editor trigger. Started and
     * stopped with the editor, so returning from the background or rotating
     * the device can never create a duplicate timer.
     */
    private val tickerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var editorTickerJob: Job? = null

    /**
     * The single observer that measures time inside the editor: it only opens
     * and closes the accumulation window, never starts its own timer.
     */
    private val lifecycleObserver = LifecycleEventObserver { source, event ->
        when (event) {
            Lifecycle.Event.ON_RESUME -> synchronized(stateLock) {
                appResumed = true
                if (editorActive && editorWindowStart == 0L) {
                    editorWindowStart = SystemClock.elapsedRealtime()
                }
            }

            Lifecycle.Event.ON_PAUSE -> synchronized(stateLock) {
                accumulateEditorLocked()
                appResumed = false
                Log.d(TAG, "Editor time paused at ${editorActiveMs}ms")
            }

            Lifecycle.Event.ON_DESTROY -> synchronized(stateLock) {
                accumulateEditorLocked()
                appResumed = false
                if (boundLifecycle === source.lifecycle) boundLifecycle = null
            }

            else -> Unit
        }
    }

    /**
     * Binds the host activity (the ticker's target) and the single lifecycle
     * observer that measures the editor cycle. Idempotent for the same
     * lifecycle and self-healing across activity recreations: a new activity
     * simply replaces the previous one while the time already accumulated in
     * the current cycle is preserved.
     */
    fun bindActivity(activity: Activity) {
        if (!AdMobConfig.ADS_ENABLED) return
        hostActivity = WeakReference(activity)
        val lifecycle = (activity as? LifecycleOwner)?.lifecycle ?: return
        synchronized(stateLock) {
            if (boundLifecycle === lifecycle) return
            accumulateEditorLocked()
            appResumed = false
            boundLifecycle?.removeObserver(lifecycleObserver)
            boundLifecycle = lifecycle
            // LifecycleRegistry replays the events needed to reach the current
            // state, so an already resumed activity restarts the clock itself.
            lifecycle.addObserver(lifecycleObserver)
        }
    }

    /**
     * Opens or closes the 3-minute editor window. Called exactly once by the
     * navigation graph when the editor enters and leaves the composition, so
     * the manager never needs to know how the screens are built. Idempotent.
     */
    fun setEditorActive(active: Boolean) {
        if (!AdMobConfig.ADS_ENABLED) return
        var startTicker = false
        synchronized(stateLock) {
            if (editorActive == active) return
            editorActive = active
            if (active) {
                if (appResumed && editorWindowStart == 0L) {
                    editorWindowStart = SystemClock.elapsedRealtime()
                }
                startTicker = true
                Log.d(TAG, "Editor cycle opened at ${editorActiveMs}ms")
            } else {
                accumulateEditorLocked()
                Log.d(TAG, "Editor cycle closed at ${editorActiveMs}ms")
            }
        }
        if (startTicker) startEditorTicker() else stopEditorTicker()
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
     * once the action trigger is met, tries to show a preloaded interstitial.
     *
     * [onContinue] is invoked exactly once and always: immediately when the
     * counter has not reached three yet, and otherwise as soon as the attempt
     * is settled (no ad, cooldown, another ad on screen, dismissed or failed).
     * No action is ever blocked waiting for an ad to load.
     *
     * The counter is incremented here but only reset by a real show: an
     * attempt that cannot happen keeps the requirement armed.
     */
    fun onRelevantAction(activity: Activity?, onContinue: () -> Unit) {
        if (!AdMobConfig.ADS_ENABLED || activity == null) {
            onContinue()
            return
        }
        val actionTriggered = synchronized(stateLock) {
            actionCount += 1
            actionCount >= ACTIONS_PER_INTERSTITIAL
        }
        if (!actionTriggered) {
            onContinue()
            return
        }
        Log.d(TAG, "Action trigger met ($actionCount relevant actions)")
        showIfPossible(activity, onContinue)
    }

    /**
     * The only place that ever shows an interstitial. Both triggers converge
     * here, so the guards (already on screen, minimum interval, ad ready) are
     * evaluated exactly once per attempt and can never be bypassed.
     */
    private fun showIfPossible(activity: Activity?, onSettled: () -> Unit) {
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            // Never attach a fullscreen ad to a screen that is going away.
            onSettled()
            return
        }
        if (showingToken.get() != null) {
            // A fullscreen ad is already up: never stack a second one.
            onSettled()
            return
        }
        if (SystemClock.elapsedRealtime() - lastShownAt < MIN_INTERVAL_BETWEEN_ADS_MS) {
            Log.d(TAG, "Minimum interval between intersticiales not reached yet")
            onSettled()
            return
        }

        val ad = try {
            InterstitialAdPreloader.pollAd(AdMobConfig.interstitialAdUnitId)
        } catch (t: Throwable) {
            Log.e(TAG, "Polling the interstitial failed", t)
            null
        }
        if (ad == null) {
            // Nothing was consumed: both requirements stay armed, so the next
            // action or editor tick simply tries to poll again.
            Log.d(TAG, "No preloaded interstitial yet, requirement kept armed")
            onSettled()
            return
        }

        val token = Any()
        if (!showingToken.compareAndSet(null, token)) {
            onSettled()
            return
        }

        val delivered = AtomicBoolean(false)
        fun settle(shown: Boolean) {
            // Releases the fullscreen slot only if this attempt still owns it.
            showingToken.compareAndSet(token, null)
            // Only a real show consumes the triggers; a failed show keeps them
            // armed so the user never pays for an interstitial he never saw.
            if (shown) resetTriggers()
            if (delivered.compareAndSet(false, true)) {
                // GMA Next-Gen delivers ad callbacks on a background thread:
                // the pending navigation must hop back to the UI thread.
                activity.runOnUiThread { onSettled() }
            }
        }

        ad.adEventCallback = object : InterstitialAdEventCallback {
            override fun onAdShowedFullScreenContent() {
                lastShownAt = SystemClock.elapsedRealtime()
                Log.d(TAG, "Interstitial shown")
            }

            override fun onAdDismissedFullScreenContent() {
                Log.d(TAG, "Interstitial dismissed")
                settle(shown = true)
            }

            override fun onAdFailedToShowFullScreenContent(fullScreenContentError: FullScreenContentError) {
                Log.w(TAG, "Interstitial failed to show: ${fullScreenContentError.message}")
                settle(shown = false)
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
            settle(shown = false)
        }
    }

    /**
     * The one and only ticker: sleeps exactly until the 3 minutes are reached,
     * re-checks the elapsed time after every wake-up (so a show that reset the
     * cycle re-arms it) and retries every [EDITOR_RETRY_MS] while the
     * requirement is met but the moment is not showable.
     */
    private fun startEditorTicker() {
        if (editorTickerJob?.isActive == true) return
        editorTickerJob = tickerScope.launch {
            while (isActive) {
                val remaining = EDITOR_TRIGGER_MS - editorElapsedMs()
                if (remaining > 0L) {
                    delay(remaining)
                    continue
                }
                val activity = hostActivity?.get()
                if (activity == null || !appResumed || activity.isFinishing || activity.isDestroyed) {
                    Log.d(TAG, "Editor time reached, waiting for a showable activity")
                    delay(EDITOR_RETRY_MS)
                    continue
                }
                Log.d(TAG, "3 minutes in the editor: attempting the interstitial")
                showIfPossible(activity) { }
                delay(EDITOR_RETRY_MS)
            }
        }
    }

    private fun stopEditorTicker() {
        editorTickerJob?.cancel()
        editorTickerJob = null
    }

    /** Restarts both triggers: a fresh counter and a fresh 3-minute cycle. */
    private fun resetTriggers() {
        synchronized(stateLock) {
            actionCount = 0
            editorActiveMs = 0L
            editorWindowStart = if (editorActive && appResumed) SystemClock.elapsedRealtime() else 0L
            Log.d(TAG, "Triggers reset after a shown interstitial")
        }
    }

    private fun editorElapsedMs(): Long = synchronized(stateLock) {
        val start = editorWindowStart
        val window = if (start > 0L) (SystemClock.elapsedRealtime() - start).coerceAtLeast(0L) else 0L
        editorActiveMs + window
    }

    private fun accumulateEditorLocked() {
        val windowStart = editorWindowStart
        editorWindowStart = 0L
        if (windowStart <= 0L) return
        editorActiveMs += (SystemClock.elapsedRealtime() - windowStart).coerceAtLeast(0L)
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
