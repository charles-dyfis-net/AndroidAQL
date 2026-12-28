package io.github.androidaql

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.service.ServicePreferences
import io.github.androidaql.ui.MainActivity
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class DevCommandSessionResetTest {

    private var savedUiPrefs: Map<String, *> = emptyMap<String, Any?>()
    private var savedDevPrefs: Map<String, *> = emptyMap<String, Any?>()
    private var savedBondPrefs: Map<String, *> = emptyMap<String, Any?>()

    private var boundService: AqlCollectorService? = null
    private var testServiceConnection: ServiceConnection? = null

    @Before
    fun setUp() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        for (perm in listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.POST_NOTIFICATIONS
        )) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, perm)
        }

        savedUiPrefs = context.getSharedPreferences(ServicePreferences.PREFS_UI, Context.MODE_PRIVATE).all.toMap()
        savedDevPrefs = context.getSharedPreferences(ServicePreferences.PREFS_DEV_KEEPALIVE, Context.MODE_PRIVATE).all.toMap()
        savedBondPrefs = context.getSharedPreferences(ServicePreferences.PREFS_QINGPING_BOND, Context.MODE_PRIVATE).all.toMap()

        context.getSharedPreferences(ServicePreferences.PREFS_UI, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(ServicePreferences.KEY_SCREENSHOT_AUTOMATION_ACTIVE, true)
            .putBoolean(ServicePreferences.KEY_DEVELOPER_MODE, true)
            .putBoolean(ServicePreferences.KEY_DEMO_DATA_ENABLED, false)
            .commit()

        context.getSharedPreferences(ServicePreferences.PREFS_QINGPING_BOND, Context.MODE_PRIVATE)
            .edit()
            .remove("auth_token_hex")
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

        restorePrefs(context, ServicePreferences.PREFS_UI, savedUiPrefs)
        restorePrefs(context, ServicePreferences.PREFS_DEV_KEEPALIVE, savedDevPrefs)
        restorePrefs(context, ServicePreferences.PREFS_QINGPING_BOND, savedBondPrefs)
    }

    @Test
    fun devCommandAppliesConfigBeforeResetSessionStateAndLogsEvent() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val service = bindCollectorService(context)
        val initialToken = ServicePreferences.getOrCreateAuthToken(context)
        val traceFile = File(context.filesDir, "hw_bringup_trace.jsonl")
        val initialLineCount = if (traceFile.exists()) traceFile.readLines().size else 0

        val devIntent = Intent(context, MainActivity::class.java).apply {
            action = AqlCollectorService.ACTION_DEV_COMMAND
            putExtra("strategy", AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE.id)
            putExtra("dedup_fdcd", false)
            putExtra("retry_sec", 5)
            putExtra("reset_session_state", true)
        }

        ActivityScenario.launch<MainActivity>(devIntent).use {
            var resetEvent: JSONObject? = null
            for (attempt in 0 until 60) {
                if (traceFile.exists()) {
                    val lines = traceFile.readLines()
                    if (lines.size > initialLineCount) {
                        for (line in lines.subList(initialLineCount, lines.size).asReversed()) {
                            if (line.contains("\"DEV_STATE_RESET\"")) {
                                resetEvent = JSONObject(line)
                                break
                            }
                        }
                    }
                }
                if (resetEvent != null) break
                SystemClock.sleep(100)
            }

            assertNotNull("Expected DEV_STATE_RESET event in hw_bringup_trace.jsonl", resetEvent)
            resetEvent!!
            assertTrue(resetEvent.getBoolean("developer_mode"))
            assertTrue(resetEvent.has("ble_scanning") && resetEvent.get("ble_scanning") is Boolean)
            assertEquals(
                AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE.id,
                resetEvent.getString("strategy")
            )
            assertFalse(resetEvent.getBoolean("dedup_fdcd"))
            assertEquals(5, resetEvent.getInt("retry_sec"))
            assertEquals(
                AqlCollectorService.currentBleIdentifierMode().name,
                resetEvent.getString("identifier_mode")
            )
            assertEquals(BuildConfig.VERSION_NAME, resetEvent.getString("version_name"))
            assertTrue(resetEvent.has("has_companion_link") && resetEvent.get("has_companion_link") is Boolean)
            assertTrue(resetEvent.getBoolean("auth_token_is_default"))
            assertFalse(resetEvent.getBoolean("demo_stream_running"))

            assertEquals(
                AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE,
                service.devConfig.strategy
            )
            assertFalse(service.devConfig.deduplicateFdcdTrace)
            assertEquals(5, service.devConfig.retryCooldownSec)
            assertTrue(ServicePreferences.isDeveloperModeEnabled(context))
            assertTrue(initialToken.contentEquals(ServicePreferences.getOrCreateAuthToken(context)))
        }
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
        return requireNotNull(boundService)
    }

    private fun restorePrefs(context: Context, name: String, snapshot: Map<String, *>) {
        val editor = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear()
        for ((k, v) in snapshot) {
            when (v) {
                is Boolean -> editor.putBoolean(k, v)
                is Int -> editor.putInt(k, v)
                is Long -> editor.putLong(k, v)
                is Float -> editor.putFloat(k, v)
                is String -> editor.putString(k, v)
                is Set<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    editor.putStringSet(k, v as Set<String>)
                }
            }
        }
        editor.commit()
    }
}
