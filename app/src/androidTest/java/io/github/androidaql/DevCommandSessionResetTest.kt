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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
            .clear()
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
        assertFalse(ServicePreferences.hasPersistedAuthToken(context))
        val initialToken = ServicePreferences.getOrCreateAuthToken(context)
        assertEquals(ServicePreferences.AUTH_TOKEN_BYTE_LENGTH, initialToken.size)
        assertTrue(ServicePreferences.hasPersistedAuthToken(context))
        val traceFile = File(context.filesDir, "hw_bringup_trace.jsonl")
        val initialLineCount = if (traceFile.exists()) traceFile.readLines().size else 0

        val devIntent = Intent(AqlCollectorService.ACTION_DEV_COMMAND).apply {
            component = ComponentName(context.packageName, MainActivity.DEV_COMMAND_ALIAS_CLASS)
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
            assertTrue(resetEvent.getBoolean("has_persisted_auth_token"))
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

    @Test
    fun authTokenStoreIsolatesPerMacTokensAndPreservesLegacyFallback() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences(ServicePreferences.PREFS_QINGPING_BOND, Context.MODE_PRIVATE)
        val macA = "58:2D:34:12:AB:BC"
        val macB = "58:2D:34:99:88:77"
        val legacyToken = ByteArray(ServicePreferences.AUTH_TOKEN_BYTE_LENGTH) { idx -> (idx + 0x10).toByte() }
        val tokenA = ByteArray(ServicePreferences.AUTH_TOKEN_BYTE_LENGTH) { idx -> (idx + 0x40).toByte() }
        val tokenB = ByteArray(ServicePreferences.AUTH_TOKEN_BYTE_LENGTH) { idx -> (idx + 0x80).toByte() }

        prefs.edit().clear().commit()
        assertFalse(ServicePreferences.hasPersistedAuthToken(context))
        assertNull(ServicePreferences.getSavedAuthToken(context, macA))

        // Legacy auth_token_hex serves as fallback for monitors without a per-MAC entry.
        prefs.edit().putString("auth_token_hex", ServicePreferences.encodeAuthTokenHex(legacyToken)).commit()
        assertTrue(ServicePreferences.hasPersistedAuthToken(context))
        assertArrayEquals(legacyToken, ServicePreferences.getSavedAuthToken(context, macA))

        // Saving a per-MAC token for macB must not overwrite macA's legacy fallback.
        ServicePreferences.saveAuthToken(context, tokenB, macB)
        assertArrayEquals(tokenB, ServicePreferences.getSavedAuthToken(context, macB))
        assertArrayEquals(legacyToken, ServicePreferences.getSavedAuthToken(context, macA))

        // Saving a per-MAC token for macA overrides its legacy fallback without regenerating.
        ServicePreferences.saveAuthToken(context, tokenA, macA)
        assertArrayEquals(tokenA, ServicePreferences.getSavedAuthToken(context, macA))
        assertArrayEquals(tokenA, ServicePreferences.getOrCreateAuthToken(context, macA))

        // Per-MAC entries alone satisfy hasPersistedAuthToken even when legacy auth_token_hex is absent.
        prefs.edit().clear().commit()
        assertFalse(ServicePreferences.hasPersistedAuthToken(context))
        ServicePreferences.saveAuthToken(context, tokenA, macA)
        assertTrue(ServicePreferences.hasPersistedAuthToken(context))
    }

    @Test
    fun devCommandTargetedAtMainActivityIsIgnored() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val service = bindCollectorService(context)
        val initialStrategy = service.devConfig.strategy
        val otherStrategy = if (initialStrategy == AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE) {
            AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP
        } else {
            AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE
        }
        val traceFile = File(context.filesDir, "hw_bringup_trace.jsonl")
        val initialLineCount = if (traceFile.exists()) traceFile.readLines().size else 0

        val directIntent = Intent(context, MainActivity::class.java).apply {
            action = AqlCollectorService.ACTION_DEV_COMMAND
            putExtra("strategy", otherStrategy.id)
            putExtra("reset_session_state", true)
        }

        ActivityScenario.launch<MainActivity>(directIntent).use {
            SystemClock.sleep(800)
            assertEquals(initialStrategy, service.devConfig.strategy)
            val newLines = if (traceFile.exists()) {
                val allLines = traceFile.readLines()
                if (allLines.size > initialLineCount) allLines.subList(initialLineCount, allLines.size) else emptyList()
            } else {
                emptyList()
            }
            assertFalse(
                "Expected direct MainActivity DEV_COMMAND intent to be ignored",
                newLines.any { it.contains("\"DEV_STATE_RESET\"") }
            )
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
