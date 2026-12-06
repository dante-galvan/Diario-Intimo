package com.secretdiarywithlock.app.ui.ads

import com.secretdiarywithlock.app.BuildConfig

/**
 * Single source of truth for every AdMob identifier used by the diary.
 *
 * [appId] is the AdMob **App ID** and must match the
 * `com.google.android.gms.ads.APPLICATION_ID` meta-data declared in
 * AndroidManifest.xml (the manifest value is injected per build type through
 * `manifestPlaceholders`). [bannerAdUnitId] and [interstitialAdUnitId] are
 * **Ad Unit IDs**; never mix the three.
 *
 * Debug builds always use Google's official sample identifiers, so a manual
 * QA session can never generate invalid traffic on the production account.
 * Release builds keep the production identifiers untouched.
 */
object AdMobConfig {
    /** Master switch. When false no ad is ever requested, shown or waited for. */
    const val ADS_ENABLED = true

    // ---- Production identifiers (the configuration that ships) ----
    const val PRODUCTION_APP_ID = "ca-app-pub-5164274166340440~9415513447"
    const val PRODUCTION_BANNER_AD_UNIT_ID = "ca-app-pub-5164274166340440/3529506802"
    const val PRODUCTION_INTERSTITIAL_AD_UNIT_ID = "ca-app-pub-5164274166340440/2216425134"

    // ---- Google's official sample identifiers (never bill the account) ----
    // App ID: must stay in sync with the debug manifestPlaceholder.
    const val TEST_APP_ID = "ca-app-pub-3940256099942544~3347511713"
    const val TEST_BANNER_AD_UNIT_ID = "ca-app-pub-3940256099942544/6300978111"
    const val TEST_INTERSTITIAL_AD_UNIT_ID = "ca-app-pub-3940256099942544/1033173712"

    /** Debug builds only ever touch the sample IDs. */
    val useTestAds: Boolean
        get() = BuildConfig.DEBUG

    /** App ID handed to the GMA SDK; the manifest uses the same value. */
    val appId: String
        get() = if (useTestAds) TEST_APP_ID else PRODUCTION_APP_ID

    /** Ad unit actually requested for banners. */
    val bannerAdUnitId: String
        get() = if (useTestAds) TEST_BANNER_AD_UNIT_ID else PRODUCTION_BANNER_AD_UNIT_ID

    /** Ad unit actually requested for interstitials. */
    val interstitialAdUnitId: String
        get() = if (useTestAds) TEST_INTERSTITIAL_AD_UNIT_ID else PRODUCTION_INTERSTITIAL_AD_UNIT_ID
}
