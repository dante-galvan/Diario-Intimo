package com.secretdiarywithlock.app.ui.ads

/**
 * Single source of truth for every AdMob identifier used by the diary.
 *
 * [APP_ID] is the AdMob **App ID** and must match the
 * `com.google.android.gms.ads.APPLICATION_ID` meta-data declared in
 * AndroidManifest.xml. [BANNER_AD_UNIT_ID] and [INTERSTITIAL_AD_UNIT_ID] are
 * **Ad Unit IDs**; never mix the three.
 *
 * While developing or running manual QA, flip [USE_TEST_ADS] to `true` so the
 * app requests Google's official sample (test) ad units, as recommended by
 * Google to avoid invalid activity on a live AdMob account. Leave it `false`
 * for the production configuration.
 */
object AdMobConfig {
    /** Master switch. When false no ad is ever requested, shown or waited for. */
    const val ADS_ENABLED = true

    /** true → Google's sample (test) ad units. false → production ad units. */
    const val USE_TEST_ADS = false

    // ---- Production identifiers (the configuration that ships) ----
    const val APP_ID = "ca-app-pub-5164274166340440~9415513447"
    const val BANNER_AD_UNIT_ID = "ca-app-pub-5164274166340440/3529506802"
    const val INTERSTITIAL_AD_UNIT_ID = "ca-app-pub-5164274166340440/2216425134"

    // ---- Google's official sample ad units (never bill the account) ----
    const val TEST_BANNER_AD_UNIT_ID = "ca-app-pub-3940256099942544/9214589741"
    const val TEST_INTERSTITIAL_AD_UNIT_ID = "ca-app-pub-3940256099942544/1033173712"

    /** Ad unit actually requested for banners; honors [USE_TEST_ADS]. */
    val bannerAdUnitId: String
        get() = if (USE_TEST_ADS) TEST_BANNER_AD_UNIT_ID else BANNER_AD_UNIT_ID

    /** Ad unit actually requested for interstitials; honors [USE_TEST_ADS]. */
    val interstitialAdUnitId: String
        get() = if (USE_TEST_ADS) TEST_INTERSTITIAL_AD_UNIT_ID else INTERSTITIAL_AD_UNIT_ID
}
