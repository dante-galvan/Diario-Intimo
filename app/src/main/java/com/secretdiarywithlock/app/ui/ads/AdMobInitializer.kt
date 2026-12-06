package com.secretdiarywithlock.app.ui.ads

import android.content.Context
import android.util.Log
import com.google.android.libraries.ads.mobile.sdk.MobileAds
import com.google.android.libraries.ads.mobile.sdk.common.RequestConfiguration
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
     * Initializes the SDK once, on a background thread.
     *
     * Device IDs are NOT ad unit IDs. [RequestConfiguration.setTestDeviceIds]
     * takes the hashed device identifiers that the SDK prints in Logcat the
     * first time an ad is requested on a physical device:
     *
     * ```
     * Use RequestConfiguration.Builder().setTestDeviceIds(Arrays.asList("..."))
     * ```
     *
     * The list is intentionally empty: debug builds already request Google's
     * sample ad units, so registering QA devices is optional and can be done
     * later without touching production identifiers.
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
                // Must run before initialize()/first request. Declared in code
                // (not only via manifest) so the policy is explicit.
                MobileAds.setRequestConfiguration(
                    RequestConfiguration.Builder()
                        .setTestDeviceIds(emptyList())
                        .build()
                )
                MobileAds.initialize(
                    appContext,
                    InitializationConfig.Builder(AdMobConfig.appId).build()
                ) {
                    Log.d(TAG, "GMA Next-Gen SDK adapters initialized")
                }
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
