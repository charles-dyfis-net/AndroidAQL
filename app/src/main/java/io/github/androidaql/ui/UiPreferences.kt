package io.github.androidaql.ui

import android.content.Context
import android.content.SharedPreferences
import io.github.androidaql.service.AqlCollectorService

internal object UiPreferences {
    const val PREFS_NAME = "aql_ui_prefs"
    const val KEY_DEVELOPER_MODE = "developer_mode"
    const val KEY_DEMO_DATA = "demo_data_enabled"
    const val KEY_DEMO_STREAM = "demo_stream_enabled"
    const val KEY_DROPOUT_GRACE_SEC = "dropout_grace_period_sec"
    const val KEY_HISTORY_METRIC = "history_metric"
    const val KEY_HISTORY_STAT = "history_stat"
    const val KEY_MOVEMENT_DISCLOSURE_VERSION = "movement_disclosure_version"
    const val KEY_LOCATION_DISCLOSURE_ACCEPTED = "location_disclosure_accepted"
    const val KEY_BLE_ONLY_MODE_CHOSEN = "ble_only_mode_chosen"
    const val KEY_SCREENSHOT_AUTOMATION = "screenshot_automation_active"
    const val DEFAULT_DROPOUT_GRACE_SEC = 45L
    val WIFI_LOSS_DEBOUNCE_OPTIONS_SEC = listOf(0L, 15L, 30L, 60L)

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isDeveloperModeEnabled(context: Context): Boolean =
        AqlCollectorService.isDeveloperModeEnabled(context)

    fun setDeveloperModeEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DEVELOPER_MODE, enabled).apply()
    }

    fun isDemoDataEnabled(context: Context): Boolean =
        AqlCollectorService.isDemoDataEnabled(context)

    fun setDemoDataEnabled(context: Context, enabled: Boolean) {
        val editor = prefs(context).edit().putBoolean(KEY_DEMO_DATA, enabled)
        if (!enabled) {
            editor.putBoolean(KEY_DEMO_STREAM, false)
        }
        editor.apply()
    }

    fun getDropoutGracePeriodSec(context: Context): Long =
        prefs(context).getLong(KEY_DROPOUT_GRACE_SEC, DEFAULT_DROPOUT_GRACE_SEC)

    fun setDropoutGracePeriodSec(context: Context, sec: Long) {
        prefs(context).edit().putLong(KEY_DROPOUT_GRACE_SEC, sec).apply()
    }

    fun getHistoryMetric(context: Context): HistoryMetric =
        HistoryMetric.fromPref(prefs(context).getString(KEY_HISTORY_METRIC, null))

    fun setHistoryMetric(context: Context, metric: HistoryMetric) {
        prefs(context).edit().putString(KEY_HISTORY_METRIC, metric.prefValue).apply()
    }

    fun getHistoryStat(context: Context): HistoryStat =
        HistoryStat.fromPref(prefs(context).getString(KEY_HISTORY_STAT, null))

    fun setHistoryStat(context: Context, stat: HistoryStat) {
        prefs(context).edit().putString(KEY_HISTORY_STAT, stat.prefValue).apply()
    }

    fun hasCompletedMovementDisclosure(context: Context): Boolean =
        prefs(context).getInt(KEY_MOVEMENT_DISCLOSURE_VERSION, 0) >= 2

    fun isBleOnlyModeChosen(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BLE_ONLY_MODE_CHOSEN, false)

    fun setMovementDisclosureChoice(context: Context, acceptedLocationAndActivity: Boolean) {
        prefs(context)
            .edit()
            .putBoolean(KEY_LOCATION_DISCLOSURE_ACCEPTED, acceptedLocationAndActivity)
            .putBoolean(KEY_BLE_ONLY_MODE_CHOSEN, !acceptedLocationAndActivity)
            .putInt(KEY_MOVEMENT_DISCLOSURE_VERSION, 2)
            .apply()
    }

    fun isScreenshotAutomationActive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SCREENSHOT_AUTOMATION, false)

    fun setScreenshotAutomationActive(context: Context, active: Boolean) {
        prefs(context).edit().putBoolean(KEY_SCREENSHOT_AUTOMATION, active).apply()
    }
}
