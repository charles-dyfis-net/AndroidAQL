package io.github.androidaql.service

import android.content.Context
import android.content.SharedPreferences
import io.github.androidaql.engine.ExcursionStateMachine

/**
 * Typed preference store and hot-path UI-flag cache for [AqlCollectorService], consolidating
 * `aql_dev_keepalive`, `aql_qingping_bond`, and service-owned keys in `aql_ui_prefs`.
 */
internal object ServicePreferences {

    const val PREFS_DEV_KEEPALIVE = "aql_dev_keepalive"
    const val PREFS_QINGPING_BOND = "aql_qingping_bond"
    const val PREFS_UI = "aql_ui_prefs"

    private const val KEY_CFG_EPOCH = "cfg_epoch"
    private const val KEY_STRATEGY = "strategy"
    private const val KEY_INTERVAL_SEC = "interval_sec"
    private const val KEY_RETRY_SEC = "retry_sec"
    private const val KEY_TRIG_FE95 = "trig_fe95"
    private const val KEY_DEDUP_FDCD = "dedup_fdcd"
    private const val KEY_FAKE_WIFI_SSID = "fake_wifi_ssid"
    private const val KEY_AUTH_TOKEN_HEX = "auth_token_hex"

    private const val DEFAULT_AUTH_TOKEN_HEX = "6e021111c28d192cfedbe04038a7f238"

    const val KEY_DEVELOPER_MODE = "developer_mode"
    const val KEY_DEMO_DATA_ENABLED = "demo_data_enabled"
    const val KEY_DEMO_STREAM_ENABLED = "demo_stream_enabled"
    const val KEY_SCREENSHOT_AUTOMATION_ACTIVE = "screenshot_automation_active"

    @Volatile
    private var cachedAuthToken: ByteArray? = null

    private fun devPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_DEV_KEEPALIVE, Context.MODE_PRIVATE)

    private fun uiPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)

    private fun bondPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_QINGPING_BOND, Context.MODE_PRIVATE)

    fun loadDevKeepAliveConfig(context: Context): AqlCollectorService.DevKeepAliveConfig {
        val prefs = devPrefs(context)
        return AqlCollectorService.DevKeepAliveConfig(
            configEpoch = prefs.getInt(KEY_CFG_EPOCH, 1),
            strategy = AqlCollectorService.KeepAlivePayloadStrategy.fromId(
                prefs.getString(KEY_STRATEGY, AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP.id)
            ),
            intervalSec = prefs.getInt(KEY_INTERVAL_SEC, 210).coerceIn(30, 600),
            retryCooldownSec = prefs.getInt(KEY_RETRY_SEC, 15).coerceIn(5, 120),
            triggerOnFe95Adv = prefs.getBoolean(KEY_TRIG_FE95, true),
            deduplicateFdcdTrace = prefs.getBoolean(KEY_DEDUP_FDCD, true)
        )
    }

    fun saveDevKeepAliveConfig(context: Context, config: AqlCollectorService.DevKeepAliveConfig) {
        devPrefs(context).edit()
            .putInt(KEY_CFG_EPOCH, config.configEpoch)
            .putString(KEY_STRATEGY, config.strategy.id)
            .putInt(KEY_INTERVAL_SEC, config.intervalSec)
            .putInt(KEY_RETRY_SEC, config.retryCooldownSec)
            .putBoolean(KEY_TRIG_FE95, config.triggerOnFe95Adv)
            .putBoolean(KEY_DEDUP_FDCD, config.deduplicateFdcdTrace)
            .apply()
    }

    fun getFakeWifiSsidOverride(context: Context): String? =
        devPrefs(context)
            .getString(KEY_FAKE_WIFI_SSID, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    fun setFakeWifiSsidOverride(context: Context, normalizedSsid: String?) {
        val editor = devPrefs(context).edit()
        if (normalizedSsid != null) {
            editor.putString(KEY_FAKE_WIFI_SSID, normalizedSsid)
        } else {
            editor.remove(KEY_FAKE_WIFI_SSID)
        }
        editor.apply()
    }

    fun getOrCreateAuthToken(context: Context): ByteArray {
        cachedAuthToken?.let { return it.copyOf() }
        val prefs = bondPrefs(context)
        val savedHex = prefs.getString(KEY_AUTH_TOKEN_HEX, null)
        val hex = if (!savedHex.isNullOrBlank() && savedHex.length == 32) {
            savedHex
        } else {
            prefs.edit().putString(KEY_AUTH_TOKEN_HEX, DEFAULT_AUTH_TOKEN_HEX).apply()
            DEFAULT_AUTH_TOKEN_HEX
        }
        val parsed = ByteArray(16) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        cachedAuthToken = parsed
        return parsed.copyOf()
    }

    fun isUsingDefaultAuthToken(context: Context): Boolean {
        val savedHex = bondPrefs(context).getString(KEY_AUTH_TOKEN_HEX, null)
        return savedHex.isNullOrBlank() || savedHex.equals(DEFAULT_AUTH_TOKEN_HEX, ignoreCase = true)
    }

    fun getWifiLossDebounceSec(context: Context): Long =
        uiPrefs(context)
            .getLong(
                AqlCollectorService.PREF_WIFI_LOSS_DEBOUNCE_SEC,
                ExcursionStateMachine.DEFAULT_WIFI_LOSS_DEBOUNCE_SEC
            )
            .coerceIn(0L, AqlCollectorService.MAX_WIFI_LOSS_DEBOUNCE_SEC)

    fun setWifiLossDebounceSec(context: Context, debounceSec: Long): Long {
        val clamped = debounceSec.coerceIn(0L, AqlCollectorService.MAX_WIFI_LOSS_DEBOUNCE_SEC)
        uiPrefs(context)
            .edit()
            .putLong(AqlCollectorService.PREF_WIFI_LOSS_DEBOUNCE_SEC, clamped)
            .apply()
        return clamped
    }

    fun getBatteryScanProfile(context: Context): AqlCollectorService.BatteryScanProfile {
        val prefs = uiPrefs(context)
        val rawProfile = prefs.getString(AqlCollectorService.PREF_BATTERY_SCAN_PROFILE, null)
        val legacyMax = prefs.getBoolean(AqlCollectorService.PREF_PREFER_MAX_SAMPLES_ON_BATTERY, false)
        return AqlCollectorService.BatteryScanProfile.fromId(rawProfile, legacyPreferMaxSamples = legacyMax)
    }

    fun setBatteryScanProfile(context: Context, profile: AqlCollectorService.BatteryScanProfile) {
        uiPrefs(context)
            .edit()
            .putString(AqlCollectorService.PREF_BATTERY_SCAN_PROFILE, profile.id)
            .putBoolean(
                AqlCollectorService.PREF_PREFER_MAX_SAMPLES_ON_BATTERY,
                profile == AqlCollectorService.BatteryScanProfile.MAX_SAMPLES
            )
            .apply()
    }

    fun isUserStoppedService(context: Context): Boolean =
        uiPrefs(context).getBoolean(AqlCollectorService.PREF_USER_STOPPED_SERVICE, false)

    fun setUserStoppedService(context: Context, stopped: Boolean) {
        uiPrefs(context)
            .edit()
            .putBoolean(AqlCollectorService.PREF_USER_STOPPED_SERVICE, stopped)
            .apply()
    }

    fun isBackgroundLocationAutoPromptSuppressed(context: Context): Boolean =
        uiPrefs(context).getBoolean(AqlCollectorService.PREF_BG_LOCATION_AUTO_PROMPT_SUPPRESSED, false)

    fun setBackgroundLocationAutoPromptSuppressed(context: Context, suppressed: Boolean) {
        uiPrefs(context)
            .edit()
            .putBoolean(AqlCollectorService.PREF_BG_LOCATION_AUTO_PROMPT_SUPPRESSED, suppressed)
            .apply()
    }

    fun isDeveloperModeEnabled(context: Context): Boolean =
        uiPrefs(context).getBoolean(KEY_DEVELOPER_MODE, false)

    fun isDemoDataEnabled(context: Context): Boolean =
        uiPrefs(context).getBoolean(KEY_DEMO_DATA_ENABLED, false)

    fun isDemoStreamEnabled(context: Context): Boolean =
        uiPrefs(context).getBoolean(KEY_DEMO_STREAM_ENABLED, false)

    fun setDemoStreamEnabled(context: Context, enabled: Boolean) {
        uiPrefs(context).edit().putBoolean(KEY_DEMO_STREAM_ENABLED, enabled).apply()
    }

    fun isScreenshotAutomationActive(context: Context): Boolean =
        uiPrefs(context).getBoolean(KEY_SCREENSHOT_AUTOMATION_ACTIVE, false)
}

/**
 * Caches frequently queried `aql_ui_prefs` boolean flags in memory so hot-path BLE packet
 * handlers and notification builders avoid repeated `SharedPreferences` map lookups.
 * Keeps a strong reference to its [SharedPreferences.OnSharedPreferenceChangeListener].
 */
internal class HotUiPrefsCache(context: Context) {

    private val uiPrefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(ServicePreferences.PREFS_UI, Context.MODE_PRIVATE)

    @Volatile
    var developerModeEnabled: Boolean = uiPrefs.getBoolean(ServicePreferences.KEY_DEVELOPER_MODE, false)
        private set

    @Volatile
    var demoDataEnabled: Boolean = uiPrefs.getBoolean(ServicePreferences.KEY_DEMO_DATA_ENABLED, false)
        private set

    @Volatile
    var screenshotAutomationActive: Boolean =
        uiPrefs.getBoolean(ServicePreferences.KEY_SCREENSHOT_AUTOMATION_ACTIVE, false)
        private set

    private var isRegistered: Boolean = false

    private val changeListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        when (key) {
            ServicePreferences.KEY_DEVELOPER_MODE ->
                developerModeEnabled = prefs.getBoolean(ServicePreferences.KEY_DEVELOPER_MODE, false)
            ServicePreferences.KEY_DEMO_DATA_ENABLED ->
                demoDataEnabled = prefs.getBoolean(ServicePreferences.KEY_DEMO_DATA_ENABLED, false)
            ServicePreferences.KEY_SCREENSHOT_AUTOMATION_ACTIVE ->
                screenshotAutomationActive = prefs.getBoolean(ServicePreferences.KEY_SCREENSHOT_AUTOMATION_ACTIVE, false)
            null -> refreshAll(prefs)
        }
    }

    fun register() {
        if (isRegistered) return
        refreshAll(uiPrefs)
        uiPrefs.registerOnSharedPreferenceChangeListener(changeListener)
        isRegistered = true
    }

    fun unregister() {
        if (!isRegistered) return
        uiPrefs.unregisterOnSharedPreferenceChangeListener(changeListener)
        isRegistered = false
    }

    private fun refreshAll(prefs: SharedPreferences) {
        developerModeEnabled = prefs.getBoolean(ServicePreferences.KEY_DEVELOPER_MODE, false)
        demoDataEnabled = prefs.getBoolean(ServicePreferences.KEY_DEMO_DATA_ENABLED, false)
        screenshotAutomationActive = prefs.getBoolean(ServicePreferences.KEY_SCREENSHOT_AUTOMATION_ACTIVE, false)
    }
}
