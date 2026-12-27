package com.example.core

import android.content.Context
import com.example.BuildConfig
import com.example.data.BrowserSettings
import com.example.data.EtpMode
import com.example.data.ThemeMode
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.StorageController

/**
 * Provides the single process-wide GeckoRuntime instance with Security Hardening:
 * - ETP Standard (DEFAULT) + Total Cookie Protection (ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS)
 *   to prevent duplicate filtering overhead with uBlock Origin (upgradable to STRICT in Settings)
 * - Safe Browsing enabled by default
 * - HTTPS-Only mode enabled by default
 * - Zero telemetry, debug-only remote debugging / console output / about:config
 */
class GeckoRuntimeProvider(private val appContext: Context) {

    @Volatile
    private var runtimeInstance: GeckoRuntime? = null

    fun getOrCreateRuntime(initialSettings: BrowserSettings = BrowserSettings()): GeckoRuntime {
        return runtimeInstance ?: synchronized(this) {
            runtimeInstance ?: createHardenedRuntime(initialSettings).also {
                runtimeInstance = it
            }
        }
    }

    fun getRuntimeIfInitialized(): GeckoRuntime? = runtimeInstance

    private fun createHardenedRuntime(settings: BrowserSettings): GeckoRuntime {
        val contentBlocking = buildContentBlockingSettings(settings.etpMode)

        val runtimeSettings = GeckoRuntimeSettings.Builder()
            .contentBlocking(contentBlocking)
            .allowInsecureConnections(
                if (settings.httpsOnly) GeckoRuntimeSettings.HTTPS_ONLY
                else GeckoRuntimeSettings.ALLOW_ALL
            )
            .preferredColorScheme(mapColorScheme(settings.themeMode))
            .remoteDebuggingEnabled(BuildConfig.DEBUG)
            .consoleOutput(BuildConfig.DEBUG)
            .debugLogging(BuildConfig.DEBUG)
            .aboutConfigEnabled(BuildConfig.DEBUG)
            .automaticFontSizeAdjustment(true)
            .extensionsProcessEnabled(true)
            .build()

        return GeckoRuntime.create(appContext, runtimeSettings)
    }

    fun applySettings(settings: BrowserSettings) {
        val runtime = runtimeInstance ?: return
        val rtSettings = runtime.settings

        rtSettings.allowInsecureConnections = if (settings.httpsOnly) {
            GeckoRuntimeSettings.HTTPS_ONLY
        } else {
            GeckoRuntimeSettings.ALLOW_ALL
        }
        rtSettings.preferredColorScheme = mapColorScheme(settings.themeMode)

        val cb = rtSettings.contentBlocking
        val isStrict = settings.etpMode == EtpMode.STRICT
        cb.setEnhancedTrackingProtectionLevel(
            if (isStrict) ContentBlocking.EtpLevel.STRICT else ContentBlocking.EtpLevel.DEFAULT
        )
        cb.setAntiTracking(
            if (isStrict) ContentBlocking.AntiTracking.STRICT else ContentBlocking.AntiTracking.DEFAULT
        )
        cb.setCookieBehavior(ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS)
        cb.setCookieBehaviorPrivateMode(ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS)
        cb.setSafeBrowsing(ContentBlocking.SafeBrowsing.DEFAULT)
    }

    fun clearAllBrowsingData(): GeckoResult<Void>? {
        val runtime = runtimeInstance ?: return null
        return runtime.storageController.clearData(StorageController.ClearFlags.ALL)
    }

    private fun buildContentBlockingSettings(etpMode: EtpMode): ContentBlocking.Settings {
        val isStrict = etpMode == EtpMode.STRICT
        return ContentBlocking.Settings.Builder()
            .enhancedTrackingProtectionLevel(
                if (isStrict) ContentBlocking.EtpLevel.STRICT else ContentBlocking.EtpLevel.DEFAULT
            )
            .antiTracking(
                if (isStrict) ContentBlocking.AntiTracking.STRICT else ContentBlocking.AntiTracking.DEFAULT
            )
            .cookieBehavior(ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS)
            .cookieBehaviorPrivateMode(ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS)
            .safeBrowsing(ContentBlocking.SafeBrowsing.DEFAULT)
            .build()
    }

    private fun mapColorScheme(mode: ThemeMode): Int = when (mode) {
        ThemeMode.SYSTEM -> GeckoRuntimeSettings.COLOR_SCHEME_SYSTEM
        ThemeMode.DARK_AMOLED -> GeckoRuntimeSettings.COLOR_SCHEME_DARK
        ThemeMode.LIGHT -> GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
    }
}
