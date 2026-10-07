package com.secretdiarywithlock.app.ui.ads

import android.content.Context
import android.util.Log
import com.google.android.libraries.ads.mobile.sdk.MobileAds
import com.google.android.libraries.ads.mobile.sdk.initialization.InitializationConfig
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The one and only GMA Next-Gen SDK initialization of the app.
 *
 * `MobileAds.initialize()` must be invoked on a background thread (otherwise
 * the app can hit an ANR) and only once, ideally when the app starts, so this
 * object guards itself with an atomic flag and exposes a suspending
 * [awaitInitialized] for the few places that need the SDK to be ready first.
 */
object AdMobInitializer {
    private const val TAG = "AdMob"

    /**
     * Safety net only: the state always settles right after `initialize()`
     * returns (the SDK itself caps adapter initialization at 30 seconds).
     */
    private const val AWAIT_TIMEOUT_MS = 30_000L

    private enum class InitState { PENDING, READY, UNAVAILABLE }

    private val started = AtomicBoolean(false)
    private val state = MutableStateFlow(InitState.PENDING)

    /** True once the single global initialization finished successfully. */
    val isInitialized: Boolean
        get() = state.value == InitState.READY

    /**
     * Suspends until the SDK is ready, until initialization failed/was
     * skipped, or until [timeoutMillis] elapses. Returns true only when ads
     * can actually be requested, so callers can simply give up on false and
     * keep working normally.
     */
    suspend fun awaitInitialized(timeoutMillis: Long = AWAIT_TIMEOUT_MS): Boolean {
        if (!AdMobConfig.ADS_ENABLED) return false
        if (isInitialized) return true
        val settled = withTimeoutOrNull(timeoutMillis) {
            state.first { it != InitState.PENDING }
        } ?: return false
        return settled == InitState.READY
    }

    /**
     * Initializes the SDK once, on a background thread, then starts
     * preloading the interstitial. Safe to call more than once: every call
     * after the first is ignored.
     */
    fun initialize(context: Context) {
        if (!AdMobConfig.ADS_ENABLED) {
            Log.d(TAG, "Ads disabled, skipping SDK initialization")
            state.value = InitState.UNAVAILABLE
            return
        }
        if (!started.compareAndSet(false, true)) return

        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                MobileAds.initialize(
                    appContext,
                    InitializationConfig.Builder(AdMobConfig.APP_ID).build()
                ) {
                    Log.d(TAG, "GMA Next-Gen SDK adapters initialized")
                }
                // The SDK is ready: keep the next interstitial warm.
                InterstitialAdManager.startPreloading()
                state.value = InitState.READY
                Log.d(TAG, "GMA Next-Gen SDK initialization complete")
            } catch (t: Throwable) {
                // Never let an ads failure take the diary down.
                Log.e(TAG, "GMA Next-Gen SDK initialization failed", t)
                state.value = InitState.UNAVAILABLE
            }
        }
    }
}
