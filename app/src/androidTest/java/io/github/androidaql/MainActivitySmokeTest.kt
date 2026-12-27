package io.github.androidaql

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.ui.LiveTabController
import io.github.androidaql.ui.MainActivity
import io.github.androidaql.ui.SettingsScreenDialog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class MainActivitySmokeTest {

    private var hadScreenshotAutomationPref = false
    private var prevScreenshotAutomationPref = false
    private var hadDeveloperModePref = false
    private var prevDeveloperModePref = false
    private var hadDemoDataPref = false
    private var prevDemoDataPref = false
    private var hadBgAutoPromptSuppressedPref = false
    private var prevBgAutoPromptSuppressedPref = false

    private var boundService: AqlCollectorService? = null
    private var testServiceConnection: ServiceConnection? = null

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE)
        hadScreenshotAutomationPref = prefs.contains(KEY_SCREENSHOT_AUTOMATION)
        prevScreenshotAutomationPref = prefs.getBoolean(KEY_SCREENSHOT_AUTOMATION, false)
        hadDeveloperModePref = prefs.contains(KEY_DEVELOPER_MODE)
        prevDeveloperModePref = prefs.getBoolean(KEY_DEVELOPER_MODE, false)
        hadDemoDataPref = prefs.contains(KEY_DEMO_DATA)
        prevDemoDataPref = prefs.getBoolean(KEY_DEMO_DATA, false)
        hadBgAutoPromptSuppressedPref = prefs.contains(AqlCollectorService.PREF_BG_LOCATION_AUTO_PROMPT_SUPPRESSED)
        prevBgAutoPromptSuppressedPref = prefs.getBoolean(AqlCollectorService.PREF_BG_LOCATION_AUTO_PROMPT_SUPPRESSED, false)

        prefs.edit()
            .putBoolean(KEY_SCREENSHOT_AUTOMATION, true)
            .putBoolean(KEY_DEVELOPER_MODE, false)
            .putBoolean(KEY_DEMO_DATA, false)
            .commit()
    }

    @After
    fun tearDown() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        testServiceConnection?.let { conn ->
            runCatching { context.unbindService(conn) }
        }
        testServiceConnection = null
        boundService = null
        runCatching { context.stopService(Intent(context, AqlCollectorService::class.java)) }

        val prefs = context.getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        if (hadScreenshotAutomationPref) {
            editor.putBoolean(KEY_SCREENSHOT_AUTOMATION, prevScreenshotAutomationPref)
        } else {
            editor.remove(KEY_SCREENSHOT_AUTOMATION)
        }
        if (hadDeveloperModePref) {
            editor.putBoolean(KEY_DEVELOPER_MODE, prevDeveloperModePref)
        } else {
            editor.remove(KEY_DEVELOPER_MODE)
        }
        if (hadDemoDataPref) {
            editor.putBoolean(KEY_DEMO_DATA, prevDemoDataPref)
        } else {
            editor.remove(KEY_DEMO_DATA)
        }
        if (hadBgAutoPromptSuppressedPref) {
            editor.putBoolean(AqlCollectorService.PREF_BG_LOCATION_AUTO_PROMPT_SUPPRESSED, prevBgAutoPromptSuppressedPref)
        } else {
            editor.remove(AqlCollectorService.PREF_BG_LOCATION_AUTO_PROMPT_SUPPRESSED)
        }
        editor.commit()
    }

    @Test
    fun testMainActivityLaunchTabNavigationRecreationAndSettingsDialog() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val service = bindCollectorService(context)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertDecorAndSystemBars(activity)

                val decorView = activity.window.decorView
                val tripsBtn = findExactButton(decorView, "Trips")
                assertNotNull("Expected 'Trips' tab button to be rendered", tripsBtn)
                assertTrue("Expected 'Trips' tab button click to succeed", tripsBtn!!.performClick())

                val historyBtn = findExactButton(decorView, "History")
                assertNotNull("Expected 'History' tab button to be rendered", historyBtn)
                assertTrue("Expected 'History' tab button click to succeed", historyBtn!!.performClick())

                val nowBtn = findExactButton(decorView, "Now")
                assertNotNull("Expected 'Now' tab button to be rendered", nowBtn)
                assertTrue("Expected 'Now' tab button click to succeed", nowBtn!!.performClick())

                val helpBtn = findExactButton(decorView, "❓ Help")
                assertNotNull("Expected Help button to be rendered", helpBtn)
                helpBtn!!.performClick()

                val settingsBtn = findExactButton(decorView, "⚙️ Settings")
                assertNotNull("Expected Settings button to be rendered", settingsBtn)
                settingsBtn!!.performClick()

                val settingsDialog = SettingsScreenDialog(
                    context = activity,
                    service = service,
                    callbacks = noOpSettingsCallbacks()
                )
                settingsDialog.show()
                settingsDialog.dismiss()
            }

            scenario.recreate()

            scenario.onActivity { recreatedActivity ->
                assertDecorAndSystemBars(recreatedActivity)
                assertNotNull(findExactButton(recreatedActivity.window.decorView, "Now"))
                assertNotNull(findExactButton(recreatedActivity.window.decorView, "Trips"))
                assertNotNull(findExactButton(recreatedActivity.window.decorView, "History"))
            }
        }
    }

    @Test
    fun testSettingsDialogBackgroundLocationStatesAndCallback() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val service = bindCollectorService(context)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                var bgRequestCount = 0
                val settingsDialog = SettingsScreenDialog(
                    context = activity,
                    service = service,
                    callbacks = noOpSettingsCallbacks(onRequestBgLocation = { bgRequestCount++ })
                )
                settingsDialog.show()

                val expectedOptionLabel = activity.packageManager.backgroundPermissionOptionLabel
                    .toString()
                    .trim()
                    .takeIf { it.isNotEmpty() }
                    ?: activity.getString(R.string.bg_location_option_fallback)

                val container = settingsDialog.getBackgroundLocationContainerForTesting()
                val subtitle = settingsDialog.getBackgroundLocationSubtitleForTesting()
                val actionBtn = settingsDialog.getBackgroundLocationActionButtonForTesting()
                assertNotNull(container)
                assertNotNull(subtitle)
                assertNotNull(actionBtn)

                // State 1: Fine location not granted -> section hidden
                settingsDialog.refreshBackgroundLocationState(hasFineLocation = false, hasBackgroundLocation = false)
                assertEquals(View.GONE, container!!.visibility)

                // State 2: Fine location granted without background location -> prompt button shown & clickable
                settingsDialog.refreshBackgroundLocationState(hasFineLocation = true, hasBackgroundLocation = false)
                assertEquals(View.VISIBLE, container.visibility)
                assertEquals(View.VISIBLE, actionBtn!!.visibility)
                assertTrue(
                    "Expected action button '${actionBtn.text}' to include '$expectedOptionLabel'",
                    actionBtn.text.toString().contains(expectedOptionLabel)
                )
                assertTrue(actionBtn.performClick())
                assertEquals(1, bgRequestCount)

                // State 3: Background location granted -> enabled copy shown & action button hidden
                settingsDialog.refreshBackgroundLocationState(hasFineLocation = true, hasBackgroundLocation = true)
                assertEquals(View.VISIBLE, container.visibility)
                assertTrue(
                    "Expected subtitle '${subtitle!!.text}' to include '$expectedOptionLabel'",
                    subtitle.text.toString().contains(expectedOptionLabel)
                )
                assertEquals(View.GONE, actionBtn.visibility)

                settingsDialog.dismiss()
            }
        }
    }

    @Test
    fun testSplitNotificationIntentsForBackgroundLocation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.ACCESS_FINE_LOCATION)
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)

        // Plain notification body tap: opens MainActivity without launching the background-location dialog
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            scenario.onActivity { activity ->
                assertFalse(
                    "Plain notification tap should not open background-location rationale dialog",
                    activity.isBackgroundLocationDialogShowing()
                )
            }
        }

        // Action button tap: opens MainActivity and launches background-location rationale dialog when needed
        val actionIntent = Intent(context, MainActivity::class.java).apply {
            action = AqlCollectorService.ACTION_REQUEST_BACKGROUND_LOCATION
        }
        ActivityScenario.launch<MainActivity>(actionIntent).use { scenario ->
            scenario.onActivity { activity ->
                val expectedOptionLabel = activity.packageManager.backgroundPermissionOptionLabel
                    .toString()
                    .trim()
                    .takeIf { it.isNotEmpty() }
                    ?: activity.getString(R.string.bg_location_option_fallback)
                if (AqlCollectorService.hasBackgroundLocationPermission(context)) {
                    assertFalse(activity.isBackgroundLocationDialogShowing())
                } else {
                    assertTrue(
                        "ACTION_REQUEST_BACKGROUND_LOCATION should show rationale dialog",
                        activity.isBackgroundLocationDialogShowing()
                    )
                    val msgText = activity.getBackgroundLocationDialogForTesting()
                        ?.findViewById<TextView>(android.R.id.message)
                        ?.text
                        ?.toString()
                        .orEmpty()
                    assertTrue(
                        "Expected rationale dialog '$msgText' to reference '$expectedOptionLabel'",
                        msgText.contains(expectedOptionLabel)
                    )
                }
            }
        }
    }

    @Test
    fun testNonRepeatingAutoBackgroundLocationPromptAfterRestrictedWake() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        for (perm in listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACTIVITY_RECOGNITION,
            Manifest.permission.POST_NOTIFICATIONS
        )) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, perm)
        }

        val prefs = context.getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_SCREENSHOT_AUTOMATION, false)
            .putBoolean(AqlCollectorService.PREF_BG_LOCATION_AUTO_PROMPT_SUPPRESSED, false)
            .commit()

        val service = bindCollectorService(context)
        service.markBackgroundWifiRestrictionForTesting()

        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            if (!AqlCollectorService.hasBackgroundLocationPermission(context)) {
                var shown = false
                for (attempt in 0 until 40) {
                    scenario.onActivity { activity ->
                        shown = activity.isBackgroundLocationDialogShowing()
                    }
                    if (shown) break
                    SystemClock.sleep(50)
                }
                assertTrue("Expected non-repeating auto background-location prompt on first foreground open", shown)
                assertTrue(
                    "Expected auto prompt suppression flag to be persisted once shown",
                    AqlCollectorService.isBackgroundLocationAutoPromptSuppressed(context)
                )
            }
        }

        // Second foreground open after another restricted wake must NOT repeat the prompt
        service.markBackgroundWifiRestrictionForTesting()
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            var consumed = false
            for (attempt in 0 until 40) {
                consumed = !service.hasEncounteredBackgroundWifiRestriction()
                if (consumed) break
                SystemClock.sleep(50)
            }
            assertTrue("Expected second launch to consume restriction state silently", consumed)
            scenario.onActivity { activity ->
                assertFalse(
                    "Auto background-location prompt must not repeat after suppression",
                    activity.isBackgroundLocationDialogShowing()
                )
            }
        }
    }

    @Test
    fun testLiveSecondaryMetricsOmitsBatteryWhenUnreported() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext

        val unreported = LiveTabController.formatSecondaryMetrics(
            context = context,
            pm25Ugm3 = 12,
            pm10Ugm3 = 15,
            tempStr = "72.5°F",
            humidityPct = 44.0f,
            batteryPct = 255,
            movementStr = "Off"
        )
        assertTrue("Expected PM2.5 value in '$unreported'", unreported.contains("PM2.5: 12 µg/m³"))
        assertTrue("Expected PM10 value in '$unreported'", unreported.contains("PM10: 15 µg/m³"))
        assertTrue("Expected Temp value in '$unreported'", unreported.contains("Temp: 72.5°F"))
        assertTrue("Expected Humidity value in '$unreported'", unreported.contains("Humidity: 44.0%"))
        assertTrue("Expected Movement value in '$unreported'", unreported.contains("Movement: Off"))
        assertFalse("Unreported battery should be omitted from '$unreported'", unreported.contains("Battery"))
        assertFalse("External power placeholder should be omitted from '$unreported'", unreported.contains("External"))

        for (pct in listOf(87, 0, 100)) {
            val reported = LiveTabController.formatSecondaryMetrics(
                context = context,
                pm25Ugm3 = 12,
                pm10Ugm3 = 15,
                tempStr = "72.5°F",
                humidityPct = 44.0f,
                batteryPct = pct,
                movementStr = "Off"
            )
            assertTrue("Expected 'Battery: $pct%' in '$reported'", reported.contains("Battery: $pct%"))
            assertFalse("External power placeholder should not appear in '$reported'", reported.contains("External"))
        }

        val placeholder = context.getString(R.string.now_secondary_metrics_placeholder)
        assertFalse("Placeholder should omit Battery: '$placeholder'", placeholder.contains("Battery"))
        assertFalse("Placeholder should omit External: '$placeholder'", placeholder.contains("External"))
    }

    private fun bindCollectorService(context: Context): AqlCollectorService {
        val latch = CountDownLatch(1)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val localBinder = binder as? AqlCollectorService.LocalBinder
                if (localBinder != null) {
                    boundService = localBinder.getService()
                }
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                boundService = null
            }
        }
        testServiceConnection = conn
        val bound = context.bindService(
            Intent(context, AqlCollectorService::class.java),
            conn,
            Context.BIND_AUTO_CREATE
        )
        assertTrue("Expected bindService to AqlCollectorService to return true", bound)
        assertTrue(
            "Timed out waiting for AqlCollectorService connection",
            latch.await(5, TimeUnit.SECONDS)
        )
        val svc = boundService
        assertNotNull("Expected non-null AqlCollectorService after bind", svc)
        return svc!!
    }

    private fun assertDecorAndSystemBars(activity: MainActivity) {
        val decorView = activity.window.decorView
        assertNotNull("Expected MainActivity window.decorView to be initialized", decorView)
        assertTrue(
            "Expected decorView to be attached to a window",
            decorView.isAttachedToWindow || decorView.rootView != null
        )
        val insetsController = WindowCompat.getInsetsController(activity.window, decorView)
        assertFalse(insetsController.isAppearanceLightStatusBars)
        assertFalse(insetsController.isAppearanceLightNavigationBars)
    }

    private fun findExactButton(root: View, label: String): Button? {
        val matches = ArrayList<View>()
        root.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_TEXT)
        return matches.firstOrNull { it is Button && it.text.toString() == label } as? Button
    }

    private fun noOpSettingsCallbacks(
        onRequestBgLocation: () -> Unit = {}
    ) = object : SettingsScreenDialog.Callbacks {
        override fun isDeveloperModeEnabled(): Boolean = false
        override fun setDeveloperModeEnabled(enabled: Boolean) {}
        override fun isDemoDataEnabled(): Boolean = false
        override fun setDemoDataEnabled(enabled: Boolean) {}
        override fun getDropoutGracePeriodSec(): Long = 45L
        override fun setDropoutGracePeriodSec(sec: Long) {}
        override fun getCompanionAssociationStatus(): Pair<Boolean, String?> = false to null
        override fun onLinkCompanionDeviceRequested() {}
        override fun onUnlinkCompanionDeviceRequested() {}
        override fun onAddWifiPlaceRequested(onSaved: () -> Unit) {}
        override fun onAddSegmentPresetRequested(onSaved: () -> Unit) {}
        override fun onEditAlertThresholdsRequested(onSaved: () -> Unit) {}
        override fun onShowHelpRequested() {}
        override fun onShareDiagnosticLogRequested() {}
        override fun onClearDailySummariesRequested() {}
        override fun onShowPrivacyDisclosureRequested() {}
        override fun onEnablePermissionsRequested() {}
        override fun onRequestBackgroundLocationRequested() {
            onRequestBgLocation()
        }
        override fun onStopServiceAndExitRequested() {}
        override fun onSettingsDismissed() {}
    }

    companion object {
        private const val UI_PREFS_NAME = "aql_ui_prefs"
        private const val KEY_SCREENSHOT_AUTOMATION = "screenshot_automation_active"
        private const val KEY_DEVELOPER_MODE = "developer_mode"
        private const val KEY_DEMO_DATA = "demo_data_enabled"
    }
}
