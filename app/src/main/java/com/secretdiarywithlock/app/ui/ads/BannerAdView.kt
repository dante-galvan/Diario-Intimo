package com.secretdiarywithlock.app.ui.ads

import android.app.Activity
import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.viewinterop.AndroidView
import com.google.android.libraries.ads.mobile.sdk.banner.AdSize
import com.google.android.libraries.ads.mobile.sdk.banner.AdView
import com.google.android.libraries.ads.mobile.sdk.banner.BannerAd
import com.google.android.libraries.ads.mobile.sdk.banner.BannerAdRequest
import com.google.android.libraries.ads.mobile.sdk.common.AdLoadCallback
import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError
import com.secretdiarywithlock.app.ui.theme.DiaryDim

/**
 * Anchored adaptive AdMob banner for Jetpack Compose, following the current
 * GMA Next-Gen recipe (`AdView.loadAd` hosted through `AndroidView`).
 *
 * The banner waits for the single SDK initialization, takes its width in
 * density-independent pixels and reserves its own slot in the layout, so it is
 * never drawn on top of the diary. Until an ad is actually loaded (and forever
 * when it is disabled or the request fails) the composable renders nothing, so
 * a missing ad never leaves a hole or breaks the screen.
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

    // The diary's own horizontal margin, so the banner reads as part of the page.
    val horizontalPad = DiaryDim.screenPad
    // Anchored adaptive banners take their width in density-independent pixels.
    val containerWidthDp = LocalWindowInfo.current.containerDpSize.width
    val adWidthDp = (containerWidthDp - horizontalPad * 2).value.toInt().coerceAtLeast(1)

    var loaded by remember { mutableStateOf(false) }
    // One AdView per composition, always created before it is loaded.
    val adView = remember { AdView(context) }

    // Compose owns the view: release it with the screen it belongs to.
    DisposableEffect(Unit) {
        onDispose { runCatching { adView.destroy() } }
    }

    LaunchedEffect(adUnitId, adWidthDp) {
        if (!AdMobInitializer.awaitInitialized()) return@LaunchedEffect

        loaded = false
        val adSize = AdSize.getLargeAnchoredAdaptiveBannerAdSize(context, adWidthDp)
        val request = BannerAdRequest.Builder(adUnitId, adSize).build()
        try {
            adView.loadAd(request, object : AdLoadCallback<BannerAd> {
                override fun onAdLoaded(ad: BannerAd) {
                    Log.d(TAG, "Banner loaded")
                    // Load callbacks arrive on a background thread.
                    activity.runOnUiThread { loaded = true }
                }

                override fun onAdFailedToLoad(adError: LoadAdError) {
                    // No ad, no reserved space: the screen simply keeps working.
                    Log.w(TAG, "Banner failed to load: $adError")
                    activity.runOnUiThread { loaded = false }
                }
            })
        } catch (t: Throwable) {
            Log.w(TAG, "Banner load crashed", t)
            loaded = false
        }
    }

    if (!loaded) return

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPad),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(factory = { adView })
    }
}

private const val TAG = "AdMob"
