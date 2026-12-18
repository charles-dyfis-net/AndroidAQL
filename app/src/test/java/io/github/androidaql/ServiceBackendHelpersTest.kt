package io.github.androidaql

import io.github.androidaql.ble.QingpingBleParser
import io.github.androidaql.engine.ExcursionStateMachine
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.service.BleScanController
import io.github.androidaql.service.CollectorPolicies
import io.github.androidaql.service.DemoReplayAndSeeder
import io.github.androidaql.service.QingpingGattProtocol
import io.github.androidaql.service.ServiceNotificationManager
import io.github.androidaql.storage.BleCollectionMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceBackendHelpersTest {

    @Test
    fun excursionStateMachineCurrentEffectiveBleModeDoesNotSwallowPendingCloseTransition() {
        val stateMachine = ExcursionStateMachine(
            gpsPauseTimeoutSec = 90L,
            excursionCloseTimeoutSec = 15L * 60L,
            wifiLossDebounceSec = 0L
        )
        stateMachine.userExcursionBleMode = BleCollectionMode.PERIODIC_GATT_KEEPALIVE

        val t0 = 1_700_000_000L
        val start = stateMachine.onBleAdvertisement(
            timestampEpochSec = t0,
            connectedKnownPlaceId = 0,
            hasConfiguredKnownPlaces = true,
            wifiIdentityAccessState = ExcursionStateMachine.WifiIdentityAccessState.AVAILABLE
        )
        assertTrue(start.startedNewExcursion)
        assertEquals(ExcursionStateMachine.CollectorState.FIELD_EXCURSION_ACTIVE, stateMachine.currentState)

        // Read effective mode repeatedly without advancing via onTimerTick — state must stay intact.
        assertEquals(BleCollectionMode.PERIODIC_GATT_KEEPALIVE, stateMachine.currentEffectiveBleMode())
        assertEquals(ExcursionStateMachine.CollectorState.FIELD_EXCURSION_ACTIVE, stateMachine.currentState)

        // Advance past excursionCloseTimeoutSec (900s) and verify the transition fires cleanly on tick.
        val futureEpochSec = t0 + stateMachine.excursionCloseTimeoutSec + 30L
        val closed = stateMachine.onTimerTick(futureEpochSec)
        assertTrue(closed.closedExcursion)
        assertEquals(ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE, closed.currentState)
        assertEquals(BleCollectionMode.PASSIVE_ONLY, stateMachine.currentEffectiveBleMode())
    }

    @Test
    fun hasStructuralStatusNotificationChangeIgnoresMetricOnlyChanges() {
        val prev = AqlCollectorService.StatusNotificationKey(
            title = "AirSlice — Home",
            body = "CO₂ 650 ppm • PM2.5 5 µg/m³",
            hasActiveExcursion = false,
            showRequestBackgroundLocationAction = false
        )

        assertFalse(
            ServiceNotificationManager.hasStructuralStatusNotificationChange(
                previousKey = prev,
                newTitle = "AirSlice — Home",
                newHasActiveExcursion = false,
                newShowRequestBackgroundLocationAction = false
            )
        )
        assertTrue(
            ServiceNotificationManager.hasStructuralStatusNotificationChange(
                previousKey = prev,
                newTitle = "AirSlice — Trip Active",
                newHasActiveExcursion = false,
                newShowRequestBackgroundLocationAction = false
            )
        )
        assertTrue(
            ServiceNotificationManager.hasStructuralStatusNotificationChange(
                previousKey = prev,
                newTitle = "AirSlice — Home",
                newHasActiveExcursion = true,
                newShowRequestBackgroundLocationAction = false
            )
        )
        assertTrue(
            ServiceNotificationManager.hasStructuralStatusNotificationChange(
                previousKey = prev,
                newTitle = "AirSlice — Home",
                newHasActiveExcursion = false,
                newShowRequestBackgroundLocationAction = true
            )
        )
    }

    @Test
    fun qingpingGattProtocolEncodesTimeSyncAuthAndSanitizesScripts() {
        assertArrayEquals(
            byteArrayOf(0x05, 0x09, 0x04, 0x03, 0x02, 0x01),
            QingpingGattProtocol.buildEpochTimeSyncCmd(0x01020304L)
        )

        val token = ByteArray(16) { idx -> (idx + 1).toByte() }
        val authCmd = QingpingGattProtocol.buildAuthCmd(0x02, token)
        assertEquals(18, authCmd.size)
        assertEquals(0x11.toByte(), authCmd[0])
        assertEquals(0x02.toByte(), authCmd[1])
        assertArrayEquals(token, authCmd.copyOfRange(2, 18))

        assertEquals(
            "a:1101;b_wifi:MySSID:<redacted>;wait:5000",
            QingpingGattProtocol.sanitizeGattScript("a:1101;b_wifi:MySSID:SuperSecret123;wait:5000")
        )
        assertEquals(
            "b_wifi:NoColon:<redacted>",
            QingpingGattProtocol.sanitizeGattScript("b_wifi:NoColon")
        )
    }

    @Test
    fun qingpingGattProtocolPlansOtaWifiAndAutoOfflineWithSingleDelayWaits() {
        val token = ByteArray(16) { 0x42 }

        val otaPlan = QingpingGattProtocol.planOtaSessionOps(
            otaUrl = "https://example.com/fw.bin",
            authToken = token,
            hasPairAWrite = true
        )
        assertTrue(otaPlan.chunkCount > 0)
        val otaWrites = otaPlan.ops.filterIsInstance<QingpingGattProtocol.PlannedGattOp.WriteChar>()
        assertTrue(otaPlan.ops.first() is QingpingGattProtocol.PlannedGattOp.ReadFirmwareRevision)
        assertTrue(otaWrites.any { it.stepLabel == "ota_a_1102" })
        assertFalse(otaWrites.any { it.stepLabel.contains("1101") })
        assertTrue(otaWrites.any { it.stepLabel == "ota_b_0108" })
        val otaCmd3Writes = otaWrites.filter { it.stepLabel.startsWith("ota_b_cmd3_c") }
        assertEquals(otaPlan.chunkCount, otaCmd3Writes.size)
        assertTrue(otaCmd3Writes.last().armsOtaWatchdogOnComplete)
        assertTrue(otaCmd3Writes.dropLast(1).none { it.armsOtaWatchdogOnComplete })
        val otaWaits = otaPlan.ops.filterIsInstance<QingpingGattProtocol.PlannedGattOp.Wait>()
        assertEquals(listOf(2L * QingpingGattProtocol.GATT_OP_STEP_DELAY_MS, 2L * QingpingGattProtocol.GATT_OP_STEP_DELAY_MS), otaWaits.map { it.durationMs })

        val wifiOps = QingpingGattProtocol.planWifiProvisioningOps(
            ssid = "MyHome",
            password = "Pass1234",
            authToken = token,
            epochSec = 1_700_000_000L
        )
        val wifiWrites = wifiOps.filterIsInstance<QingpingGattProtocol.PlannedGattOp.WriteChar>()
        assertTrue(wifiWrites.any { it.stepLabel == "wifi_a_1101" && it.marksWindowReset1101 })
        val wifiCredWrites = wifiWrites.filter { it.stepLabel.startsWith("wifi_b_creds_c") }
        assertTrue(wifiCredWrites.isNotEmpty())
        assertTrue(wifiCredWrites.all { it.redactPayload && it.summaryLabel.contains("<redacted>") && !it.summaryLabel.contains("Pass1234") })
        val wifiWaits = wifiOps.filterIsInstance<QingpingGattProtocol.PlannedGattOp.Wait>().map { it.durationMs }
        assertTrue(wifiWaits.contains(25L * QingpingGattProtocol.GATT_OP_STEP_DELAY_MS))
        assertTrue(wifiWaits.contains(62L * QingpingGattProtocol.GATT_OP_STEP_DELAY_MS))
        assertTrue(wifiWaits.contains(12L * QingpingGattProtocol.GATT_OP_STEP_DELAY_MS))

        val autoOfflineOps = QingpingGattProtocol.planAutoOfflineSetupOps(
            authToken = token,
            epochSec = 1_700_000_000L,
            hasPairBWrite = true
        )
        val offlineWrites = autoOfflineOps.filterIsInstance<QingpingGattProtocol.PlannedGattOp.WriteChar>()
        assertTrue(offlineWrites.any { it.stepLabel == "auto_offline_1101" && it.marksWindowReset1101 })
        assertTrue(offlineWrites.any { it.stepLabel == "auto_offline_1102" })
        assertTrue(offlineWrites.any { it.stepLabel == "auto_offline_0509" })
        assertTrue(offlineWrites.any { it.stepLabel == "auto_offline_b_0108" })
        assertTrue(offlineWrites.any { it.stepLabel.startsWith("auto_offline_b_mqtt_c") })
        assertEquals(
            listOf(12L * QingpingGattProtocol.GATT_OP_STEP_DELAY_MS),
            autoOfflineOps.filterIsInstance<QingpingGattProtocol.PlannedGattOp.Wait>().map { it.durationMs }
        )
    }

    @Test
    fun qingpingGattProtocolPlansKeepAliveScriptsAndNotifies() {
        val token = ByteArray(16) { 0x1A }
        val nowMs = 50_000_000L

        assertTrue(
            QingpingGattProtocol.planPeriodicKeepAliveOps(
                strategy = AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE,
                authToken = token,
                epochSec = 1_700_000_000L,
                lastWindowReset1101Ms = 0L,
                nowMs = nowMs
            ).isEmpty()
        )

        val syncOnly = QingpingGattProtocol.planPeriodicKeepAliveOps(
            strategy = AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509,
            authToken = token,
            epochSec = 1_700_000_000L,
            lastWindowReset1101Ms = 1L,
            nowMs = nowMs
        )
        assertEquals(listOf("rtc_time_sync_0509"), syncOnly.filterIsInstance<QingpingGattProtocol.PlannedGattOp.WriteChar>().map { it.stepLabel })

        val before24m = QingpingGattProtocol.planPeriodicKeepAliveOps(
            strategy = AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509_PLUS_24M_1101,
            authToken = token,
            epochSec = 1_700_000_000L,
            lastWindowReset1101Ms = nowMs - (QingpingGattProtocol.PERIODIC_24M_RESET_INTERVAL_MS - 1_000L),
            nowMs = nowMs
        )
        assertEquals(listOf("rtc_time_sync_0509"), before24m.filterIsInstance<QingpingGattProtocol.PlannedGattOp.WriteChar>().map { it.stepLabel })

        val at24m = QingpingGattProtocol.planPeriodicKeepAliveOps(
            strategy = AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509_PLUS_24M_1101,
            authToken = token,
            epochSec = 1_700_000_000L,
            lastWindowReset1101Ms = nowMs - QingpingGattProtocol.PERIODIC_24M_RESET_INTERVAL_MS,
            nowMs = nowMs
        )
        assertEquals(
            listOf("periodic_24m_bond_1101", "auth_confirm_1102", "rtc_time_sync_0509"),
            at24m.filterIsInstance<QingpingGattProtocol.PlannedGattOp.WriteChar>().map { it.stepLabel }
        )
        assertTrue(at24m.filterIsInstance<QingpingGattProtocol.PlannedGattOp.WriteChar>().first().marksWindowReset1101)

        val scriptOps = QingpingGattProtocol.planOneShotScriptOps(
            script = "a:1101;a:1102;a:0509;a:0102;b:0108;c:aa;b_ltv:4:hello;b_wifi:Net:Secret;b_hist_std;b_mqtt:1.2.3.4:1883;b_ota:https://fw;wait:1000",
            authToken = token,
            epochSec = 1_700_000_000L
        )
        val cccdPairs = scriptOps.filterIsInstance<QingpingGattProtocol.PlannedGattOp.EnableCccd>().map { it.pair }
        assertEquals(
            listOf(
                QingpingGattProtocol.CharPair.PAIR_A,
                QingpingGattProtocol.CharPair.PAIR_B,
                QingpingGattProtocol.CharPair.PAIR_C
            ),
            cccdPairs
        )
        assertTrue(scriptOps.filterIsInstance<QingpingGattProtocol.PlannedGattOp.WriteChar>().any {
            it.stepLabel.startsWith("script_b_wifi") && it.redactPayload && !it.summaryLabel.contains("Secret")
        })
        assertEquals(
            listOf(3L * QingpingGattProtocol.GATT_OP_STEP_DELAY_MS),
            scriptOps.filterIsInstance<QingpingGattProtocol.PlannedGattOp.Wait>().map { it.durationMs }
        )

        assertEquals(true, QingpingGattProtocol.parseWifiAssocNotify("000e", byteArrayOf(0x02, 0x01, 0x01)))
        assertEquals(false, QingpingGattProtocol.parseWifiAssocNotify("000e", byteArrayOf(0x02, 0x01, 0x00)))
        assertNull(QingpingGattProtocol.parseWifiAssocNotify("000b", byteArrayOf(0x02, 0x01, 0x01)))
        assertNull(QingpingGattProtocol.parseWifiAssocNotify("000e", byteArrayOf(0x02, 0x01)))

        assertTrue(
            QingpingGattProtocol.isWithinUnprovisionedKeepAliveWindow(
                strategy = AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509,
                isProvisionedNormalMode = false,
                isBtHomeV2 = false,
                lastHeardMs = nowMs - 60_000L,
                nowMs = nowMs
            )
        )
        assertFalse(
            QingpingGattProtocol.isWithinUnprovisionedKeepAliveWindow(
                strategy = AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE,
                isProvisionedNormalMode = false,
                isBtHomeV2 = false,
                lastHeardMs = nowMs - 60_000L,
                nowMs = nowMs
            )
        )
        assertFalse(
            QingpingGattProtocol.isWithinUnprovisionedKeepAliveWindow(
                strategy = AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509,
                isProvisionedNormalMode = true,
                isBtHomeV2 = false,
                lastHeardMs = nowMs - 60_000L,
                nowMs = nowMs
            )
        )

        assertTrue(
            QingpingGattProtocol.shouldArm24mWindowResetOnExcursionStart(
                strategy = AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509_PLUS_24M_1101,
                isProvisionedNormalMode = false,
                lastWindowReset1101Ms = nowMs - QingpingGattProtocol.EXCURSION_24M_RESET_ARM_THRESHOLD_MS,
                nowMs = nowMs
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldArm24mWindowResetOnExcursionStart(
                strategy = AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509,
                isProvisionedNormalMode = false,
                lastWindowReset1101Ms = nowMs - QingpingGattProtocol.EXCURSION_24M_RESET_ARM_THRESHOLD_MS,
                nowMs = nowMs
            )
        )

        assertTrue(
            QingpingGattProtocol.shouldInitiatePeriodicGattKeepAlive(
                isOtaInFlight = false,
                strategy = AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509,
                isPassiveBroadcastActive = false,
                hasDevice = true,
                hasActiveGatt = false,
                lastHeardMs = nowMs - 10_000L,
                lastPeriodicPokeMs = nowMs - 220_000L,
                lastAutoAttemptMs = nowMs - 20_000L,
                intervalMs = 210_000L,
                retryMs = 15_000L,
                nowMs = nowMs
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldInitiatePeriodicGattKeepAlive(
                isOtaInFlight = true,
                strategy = AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509,
                isPassiveBroadcastActive = false,
                hasDevice = true,
                hasActiveGatt = false,
                lastHeardMs = nowMs - 10_000L,
                lastPeriodicPokeMs = nowMs - 220_000L,
                lastAutoAttemptMs = nowMs - 20_000L,
                intervalMs = 210_000L,
                retryMs = 15_000L,
                nowMs = nowMs
            )
        )
    }

    @Test
    fun bleScanControllerDetectsFe95ResetWithoutFalseWrapAround() {
        assertTrue(BleScanController.isFe95FrameCounterReset(prevCount = 50, newCount = 0))
        assertFalse(BleScanController.isFe95FrameCounterReset(prevCount = 254, newCount = 1))
        assertFalse(BleScanController.isFe95FrameCounterReset(prevCount = null, newCount = 0))
        assertFalse(BleScanController.isFe95FrameCounterReset(prevCount = 4, newCount = 0))
    }

    @Test
    fun demoReplayAndSeederBuildsValidSyntheticCgdn1Frame() {
        val decoded = DemoReplayAndSeeder.buildSyntheticCgdn1Frame(
            co2Ppm = 842,
            pm25Ugm3 = 14,
            pm10Ugm3 = 19,
            tempX10 = 223,
            humX10 = 465,
            batteryPct = 87,
            rssiDbm = -61,
            timestampMs = 1_700_000_000_000L
        )
        assertNotNull(decoded)
        decoded!!
        assertEquals(842, decoded.co2Ppm)
        assertEquals(14, decoded.pm25Ugm3)
        assertEquals(19, decoded.pm10Ugm3)
        assertEquals(22.3f, decoded.temperatureC!!, 0.01f)
        assertEquals(46.5f, decoded.humidityPct!!, 0.01f)
        assertEquals(87, decoded.batteryPct)
        assertEquals(-61, decoded.rssiDbm)
        assertEquals(QingpingBleParser.fromHexString("582D3412ABCD").size, 6)
    }

    @Test
    fun collectorPoliciesShouldResumePersistedDemoStreamEnforcesAllGuards() {
        assertTrue(
            CollectorPolicies.shouldResumePersistedDemoStream(
                isDemoDataEnabled = true,
                isDemoStreamPersisted = true,
                isDemoStreamRunning = false,
                isUserStopping = false
            )
        )
        assertFalse(
            CollectorPolicies.shouldResumePersistedDemoStream(
                isDemoDataEnabled = false,
                isDemoStreamPersisted = true,
                isDemoStreamRunning = false,
                isUserStopping = false
            )
        )
        assertFalse(
            CollectorPolicies.shouldResumePersistedDemoStream(
                isDemoDataEnabled = true,
                isDemoStreamPersisted = false,
                isDemoStreamRunning = false,
                isUserStopping = false
            )
        )
        assertFalse(
            CollectorPolicies.shouldResumePersistedDemoStream(
                isDemoDataEnabled = true,
                isDemoStreamPersisted = true,
                isDemoStreamRunning = true,
                isUserStopping = false
            )
        )
        assertFalse(
            CollectorPolicies.shouldResumePersistedDemoStream(
                isDemoDataEnabled = true,
                isDemoStreamPersisted = true,
                isDemoStreamRunning = false,
                isUserStopping = true
            )
        )
    }
}
