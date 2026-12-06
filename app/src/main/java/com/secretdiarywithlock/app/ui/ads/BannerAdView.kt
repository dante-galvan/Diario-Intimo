package com.secretdiarywithlock.app.ui.ads

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.android.libraries.ads.mobile.sdk.banner.AdSize
import com.google.android.libraries.ads.mobile.sdk.banner.AdView
import com.google.android.libraries.ads.mobile.sdk.banner.BannerAd
import com.google.android.libraries.ads.mobile.sdk.banner.BannerAdRequest
import com.google.android.libraries.ads.mobile.sdk.common.AdLoadCallback
import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError
import com.secretdiarywithlock.app.ui.theme.DiaryDim
import com.secretdiarywithlock.app.ui.theme.LocalDiaryColors

/**
 * Anchored adaptive AdMob banner for Jetpack Compose, following the current
 * GMA Next-Gen recipe (`AdView.loadAd` hosted through `AndroidView`).
 *
 * Safety rules baked into this composable:
 *
 * - The ad slot has a **reserved height** even before the ad loads, so the
 *   banner never makes the rest of the screen jump under the user's finger
 *   (a layout shift can turn an intended tap into an ad click).
 * - A 1 dp divider plus 12 dp of separation keep the banner visually and
 *   physically apart from every control above it.
 * - The [AdView] is created once per screen/width with `remember` and destroyed
 *   with the composition; it is never recreated on recomposition.
 * - The banner is not refreshed by any local timer: AdMob's own refresh policy
 *   is respected.
 * - The GMA Next-Gen 1.5.0 `AdView` exposes `destroy()` but no `pause()` /
 *   `resume()`; lifecycle destruction is handled explicitly and load callbacks
 *   never touch a disposed activity.
 *
 * This composable must not be used on the lock screen, the recovery screen or
 * anywhere near the editor/keyboard.
 */
@Composable
fun BannerAdView(
    modifier: Modifier = Modifier,
    adUnitId: String = AdMobConfig.bannerAdUnitId
) {
    if (!AdMobConfig.ADS_ENABLED) return
    if (LocalInspectionMode.current) return

    val context = LocalContext.current
    val activity = context as? Activity ?: return
    val lifecycleOwner = LocalLifecycleOwner.current
    val colors = LocalDiaryColors.current

    // The diary's own horizontal margin, so the banner reads as part of the page.
    val horizontalPad = DiaryDim.screenPad
    // Anchored adaptive banners take their width in density-independent pixels.
    val containerWidthDp = LocalWindowInfo.current.containerDpSize.width
    val adWidthDp = (containerWidthDp - horizontalPad * 2).value.toInt().coerceAtLeast(1)

    // Same size for the request and the reserved slot, so nothing shifts.
    val adSize = remember(context, adWidthDp) {
        runCatching {
            AdSize.getLargeAnchoredAdaptiveBannerAdSize(context, adWidthDp)
        }.getOrElse { AdSize.BANNER }
    }
    val adHeight = remember(adSize) {
        adSize.height.coerceAtLeast(AdSize.BANNER_HEIGHT).dp
    }

    // One AdView per screen/width, created before it is loaded.
    val adView = remember(adUnitId, adWidthDp) { AdView(context) }
    var loaded by remember(adUnitId, adWidthDp) { mutableStateOf(false) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    // Compose owns the view: release it with the screen it belongs to.
    DisposableEffect(lifecycleOwner, adView) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                runCatching { adView.destroy() }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { adView.destroy() }
        }
    }

    // One request per adUnit/width. Recomposition never reloads; there is no
    // local refresh timer.
    LaunchedEffect(adUnitId, adWidthDp) {
        if (!AdMobInitializer.awaitInitialized()) return@LaunchedEffect

        loaded = false
        val request = BannerAdRequest.Builder(adUnitId, adSize).build()
        try {
            adView.loadAd(request, object : AdLoadCallback<BannerAd> {
                override fun onAdLoaded(ad: BannerAd) {
                    Log.d(TAG, "Banner loaded")
                    // Load callbacks may arrive on a background thread.
                    mainHandler.post { loaded = true }
                }

                override fun onAdFailedToLoad(adError: LoadAdError) {
                    // The slot stays reserved; the diary keeps working.
                    Log.w(TAG, "Banner failed to load: $adError")
                    mainHandler.post { loaded = false }
                }
            })
        } catch (t: Throwable) {
            Log.w(TAG, "Banner load crashed", t)
            loaded = false
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        HorizontalDivider(
            thickness = DiaryDim.dividerHeight,
            color = colors.edge.copy(alpha = 0.7f)
        )
        Spacer(Modifier.height(DiaryDim.space3))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(adHeight),
            contentAlignment = Alignment.Center
        ) {
            // Until an ad is loaded the slot is intentionally empty but keeps
            // its size, so controls above never move when the ad arrives.
            if (loaded) {
                AndroidView(
                    factory = { adView },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = horizontalPad)
                )
            }
        }
    }
}

private const val TAG = "AdMob"
