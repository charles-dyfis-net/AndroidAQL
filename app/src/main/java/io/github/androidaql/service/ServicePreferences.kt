package io.github.androidaql.service

import android.content.Context
import android.content.SharedPreferences
import io.github.androidaql.engine.ExcursionStateMachine
import java.security.SecureRandom
import java.util.Locale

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
    const val AUTH_TOKEN_BYTE_LENGTH = 16
    private const val KEY_AUTH_TOKEN_HEX = "auth_token_hex"
    private const val KEY_AUTH_TOKEN_HEX_PREFIX = "auth_token_hex_"

    const val KEY_DEVELOPER_MODE = "developer_mode"
    const val KEY_DEMO_DATA_ENABLED = "demo_data_enabled"
    const val KEY_DEMO_STREAM_ENABLED = "demo_stream_enabled"
    const val KEY_SCREENSHOT_AUTOMATION_ACTIVE = "screenshot_automation_active"

    private val secureRandom = SecureRandom()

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

    internal fun normalizeAuthTokenMac(deviceAddress: String?): String? {
        if (deviceAddress.isNullOrBlank()) return null
        val cleaned = buildString(deviceAddress.length) {
            for (ch in deviceAddress) {
                if (ch != ':' && ch != '-' && !ch.isWhitespace()) {
                    append(ch)
                }
            }
        }.uppercase(Locale.US)
        if (cleaned.length != 12) return null
        for (ch in cleaned) {
            if (ch !in '0'..'9' && ch !in 'A'..'F') return null
        }
        return cleaned
    }

    internal fun authTokenPrefKeyForMac(deviceAddress: String?): String? =
        normalizeAuthTokenMac(deviceAddress)?.let { "$KEY_AUTH_TOKEN_HEX_PREFIX$it" }

    internal fun encodeAuthTokenHex(token: ByteArray): String {
        require(token.size == AUTH_TOKEN_BYTE_LENGTH) {
            "Auth token must be $AUTH_TOKEN_BYTE_LENGTH bytes (got ${token.size})"
        }
        val hexChars = CharArray(AUTH_TOKEN_BYTE_LENGTH * 2)
        val digits = "0123456789abcdef"
        for (i in 0 until AUTH_TOKEN_BYTE_LENGTH) {
            val v = token[i].toInt() and 0xFF
            hexChars[i * 2] = digits[v ushr 4]
            hexChars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hexChars)
    }

    internal fun parseAuthTokenHex(hex: String?): ByteArray? {
        val trimmed = hex?.trim() ?: return null
        if (trimmed.length != AUTH_TOKEN_BYTE_LENGTH * 2) return null
        for (ch in trimmed) {
            val isHex = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
            if (!isHex) return null
        }
        return ByteArray(AUTH_TOKEN_BYTE_LENGTH) { i ->
            trimmed.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun generateRandomAuthToken(): ByteArray =
        ByteArray(AUTH_TOKEN_BYTE_LENGTH).also { secureRandom.nextBytes(it) }

    fun getSavedAuthToken(context: Context, deviceAddress: String? = null): ByteArray? {
        val prefs = bondPrefs(context)
        val macKey = authTokenPrefKeyForMac(deviceAddress)
        if (macKey != null) {
            parseAuthTokenHex(prefs.getString(macKey, null))?.let { return it }
        }
        return parseAuthTokenHex(prefs.getString(KEY_AUTH_TOKEN_HEX, null))
    }

    fun getOrCreateAuthToken(context: Context, deviceAddress: String? = null): ByteArray {
        getSavedAuthToken(context, deviceAddress)?.let { return it }
        val fresh = generateRandomAuthToken()
        saveAuthToken(context, fresh, deviceAddress)
        return fresh.copyOf()
    }

    fun saveAuthToken(context: Context, token: ByteArray, deviceAddress: String? = null) {
        val hex = encodeAuthTokenHex(token)
        val macKey = authTokenPrefKeyForMac(deviceAddress)
        val targetKey = macKey ?: KEY_AUTH_TOKEN_HEX
        bondPrefs(context).edit().putString(targetKey, hex).apply()
    }

    fun hasPersistedAuthToken(context: Context): Boolean {
        val prefs = bondPrefs(context)
        if (parseAuthTokenHex(prefs.getString(KEY_AUTH_TOKEN_HEX, null)) != null) return true
        return prefs.all.any { (key, value) ->
            key.startsWith(KEY_AUTH_TOKEN_HEX_PREFIX) &&
                value is String &&
                parseAuthTokenHex(value) != null
        }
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
