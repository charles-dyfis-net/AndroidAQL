package io.github.androidaql.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.util.TempUnitPreference
import io.github.androidaql.util.TemperatureUnitFormatter
import java.io.File
import java.time.LocalDate

internal class ScreenshotPresetRunner {
    interface Host {
        fun dismissAllDialogs()
        fun setDeveloperModeEnabled(enabled: Boolean)
        fun setDemoDataEnabled(enabled: Boolean)
        fun switchTab(index: Int)
        fun openDemoTrip(excursionId: Long, latestExcursionId: Long, editMode: Boolean)
        fun applySeedDemoView()
        fun applyDemoEditDivider()
        fun applyDemoSegmentModal()
        fun applyDemoLandscapeEdit()
        fun applyDemoNowDashboard(service: AqlCollectorService)
        fun showSettingsModalAndCapture(outFile: File)
        fun applyDemoHistoryCalendar(focusDate: LocalDate)
    }

    var pendingPreset: String? = null
        private set

    fun saveState(outState: Bundle) {
        pendingPreset?.let { outState.putString(KEY_PENDING_SCREENSHOT_PRESET, it) }
    }

    fun restoreState(savedInstanceState: Bundle) {
        pendingPreset = savedInstanceState.getString(KEY_PENDING_SCREENSHOT_PRESET)
    }

    fun captureFromIntent(activity: AppCompatActivity, sourceIntent: Intent?) {
        if (sourceIntent != null &&
            MainActivity.isDevCommandEntryIntent(sourceIntent) &&
            AqlCollectorService.isDebugBuild(activity) &&
            sourceIntent.hasExtra("show_touch_overlay")
        ) {
            TouchIndicatorOverlay.isEnabled = sourceIntent.getBooleanExtra("show_touch_overlay", false)
            if (TouchIndicatorOverlay.isEnabled) {
                TouchIndicatorOverlay.installOnWindow(activity.window)
            }
        }
        if (sourceIntent != null &&
            MainActivity.isDevCommandEntryIntent(sourceIntent) &&
            AqlCollectorService.isDevCommandAuthorized(activity)
        ) {
            sourceIntent.getStringExtra("screenshot_preset")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { preset ->
                    pendingPreset = preset
                    UiPreferences.setMovementDisclosureChoice(activity, acceptedLocationAndActivity = false)
                    UiPreferences.setScreenshotAutomationActive(activity, true)
                }
        }
    }

    fun tryApply(activity: AppCompatActivity, service: AqlCollectorService?, host: Host) {
        val preset = pendingPreset ?: return
        if (service == null) return
        if (!AqlCollectorService.isDevCommandAuthorized(activity)) {
            pendingPreset = null
            return
        }
        pendingPreset = null
        host.dismissAllDialogs()

        fun prepareDemoExcursion(reseed: Boolean): Long {
            if (service.metadataDb.getKnownPlaces().isEmpty()) {
                service.metadataDb.createKnownPlaceWithWifi("Home", "ChicagoHome-5G", "AA:BB:CC:11:22:33")
            }
            val homePlaceId = service.metadataDb.getKnownPlaces().first().id
            service.setManualKnownPlaceOverride(homePlaceId)

            if (reseed) {
                for (exc in service.metadataDb.getExcursions()) {
                    service.detachActiveExcursionIfMatching(exc.id)
                    service.metadataDb.deleteExcursion(exc.id)
                }
                return service.seedDemoChicagoExcursion()
            }

            for (exc in service.metadataDb.getExcursions()) {
                if (!exc.title.startsWith("Demo:")) {
                    service.detachActiveExcursionIfMatching(exc.id)
                    service.metadataDb.deleteExcursion(exc.id)
                }
            }
            return service.metadataDb.getExcursions()
                .firstOrNull { it.title.startsWith("Demo:") }
                ?.id
                ?: service.seedDemoChicagoExcursion()
        }

        fun selectDemoMode(reseed: Boolean, editMode: Boolean) {
            host.setDeveloperModeEnabled(false)
            TemperatureUnitFormatter.setPreference(activity, TempUnitPreference.FAHRENHEIT)
            val demoId = prepareDemoExcursion(reseed)
            val latestId = service.metadataDb.getExcursions().firstOrNull()?.id ?: demoId
            host.openDemoTrip(demoId, latestId, editMode)
            host.switchTab(1)
        }

        when (preset) {
            "seed_demo_view" -> {
                selectDemoMode(reseed = true, editMode = false)
                host.applySeedDemoView()
            }
            "demo_edit_divider" -> {
                selectDemoMode(reseed = false, editMode = true)
                host.applyDemoEditDivider()
            }
            "demo_segment_modal" -> {
                selectDemoMode(reseed = false, editMode = false)
                host.applyDemoSegmentModal()
            }
            "demo_landscape_edit" -> {
                selectDemoMode(reseed = false, editMode = true)
                host.applyDemoLandscapeEdit()
            }
            "demo_now_dashboard" -> {
                host.setDeveloperModeEnabled(false)
                host.setDemoDataEnabled(false)
                TemperatureUnitFormatter.setPreference(activity, TempUnitPreference.FAHRENHEIT)
                service.seedDemoNowDashboard()
                host.switchTab(0)
                host.applyDemoNowDashboard(service)
            }
            "demo_settings" -> {
                host.setDeveloperModeEnabled(false)
                host.setDemoDataEnabled(false)
                TemperatureUnitFormatter.setPreference(activity, TempUnitPreference.FAHRENHEIT)
                service.seedDemoNowDashboard()
                host.switchTab(0)
                host.showSettingsModalAndCapture(File(activity.filesDir, "screenshot_settings_full.png"))
            }
            "demo_history_calendar" -> {
                host.setDeveloperModeEnabled(false)
                host.setDemoDataEnabled(false)
                TemperatureUnitFormatter.setPreference(activity, TempUnitPreference.FAHRENHEIT)
                service.alertEvaluator.co2WarningThresholdPpm = 1000
                service.alertEvaluator.co2CriticalThresholdPpm = 2000
                service.alertEvaluator.pm25WarningThresholdUgm3 = 25
                service.alertEvaluator.pm25CriticalThresholdUgm3 = 55
                val focusDate = service.seedDemoHistoryCalendar()
                host.switchTab(2)
                host.applyDemoHistoryCalendar(focusDate)
            }
        }
    }

    companion object {
        private const val KEY_PENDING_SCREENSHOT_PRESET = "pendingScreenshotPreset"
    }
}
