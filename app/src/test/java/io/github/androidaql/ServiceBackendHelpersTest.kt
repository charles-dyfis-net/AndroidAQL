package io.github.androidaql

import io.github.androidaql.ble.BleIdentifierMode
import io.github.androidaql.ble.QingpingBleParser
import io.github.androidaql.ble.QingpingFrameAssembler
import io.github.androidaql.engine.ExcursionStateMachine
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.service.BleScanController
import io.github.androidaql.service.CollectorPolicies
import io.github.androidaql.service.DemoReplayAndSeeder
import io.github.androidaql.service.QingpingGattProtocol
import io.github.androidaql.service.ServiceNotificationManager
import io.github.androidaql.service.ServicePreferences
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
        assertTrue(otaWrites.any { it.stepLabel == "ota_a_1102" && it.waitsForAuthConfirmReply && it.redactPayload })
        assertFalse(otaWrites.any { it.stepLabel.contains("1101") })
        assertTrue(otaWrites.any { it.stepLabel == "ota_b_0108" })
        val otaCmd3Writes = otaWrites.filter { it.stepLabel.startsWith("ota_b_cmd3_c") }
        assertEquals(otaPlan.chunkCount, otaCmd3Writes.size)
        assertTrue(otaCmd3Writes.all { it.marksTerminalExplicitWrite })
        assertTrue(otaWrites.filterNot { it.stepLabel.startsWith("ota_b_cmd3_c") }.none { it.marksTerminalExplicitWrite })
        assertTrue(otaCmd3Writes.last().armsOtaWatchdogOnComplete)
        assertTrue(otaCmd3Writes.dropLast(1).none { it.armsOtaWatchdogOnComplete })
        val otaWaits = otaPlan.ops.filterIsInstance<QingpingGattProtocol.PlannedGattOp.Wait>()
        assertEquals(listOf(2L * QingpingGattProtocol.GATT_OP_STEP_DELAY_MS), otaWaits.map { it.durationMs })

        val wifiOps = QingpingGattProtocol.planWifiProvisioningOps(
            ssid = "MyHome",
            password = "Pass1234",
            authToken = token,
            epochSec = 1_700_000_000L
        )
        val wifiWrites = wifiOps.filterIsInstance<QingpingGattProtocol.PlannedGattOp.WriteChar>()
        assertTrue(wifiWrites.any { it.stepLabel == "wifi_a_1101" && it.marksWindowReset1101 && it.redactPayload })
        assertTrue(wifiWrites.any { it.stepLabel == "wifi_a_1102" && it.waitsForAuthConfirmReply && it.redactPayload })
        val wifiCredWrites = wifiWrites.filter { it.stepLabel.startsWith("wifi_b_creds_c") }
        assertTrue(wifiCredWrites.isNotEmpty())
        assertTrue(wifiCredWrites.all { it.marksTerminalExplicitWrite })
        assertTrue(wifiWrites.filterNot { it.stepLabel.startsWith("wifi_b_creds_c") }.none { it.marksTerminalExplicitWrite })
        assertTrue(wifiCredWrites.all { it.redactPayload && it.summaryLabel.contains("<redacted>") && !it.summaryLabel.contains("Pass1234") })
        val wifiWaits = wifiOps.filterIsInstance<QingpingGattProtocol.PlannedGattOp.Wait>().map { it.durationMs }
        assertTrue(wifiWaits.contains(25L * QingpingGattProtocol.GATT_OP_STEP_DELAY_MS))
        assertTrue(wifiWaits.contains(62L * QingpingGattProtocol.GATT_OP_STEP_DELAY_MS))
        assertTrue(wifiWaits.contains(12L * QingpingGattProtocol.GATT_OP_STEP_DELAY_MS))
        val assocWaitIdx = wifiOps.indexOfFirst {
            it is QingpingGattProtocol.PlannedGattOp.Wait &&
                it.durationMs == 62L * QingpingGattProtocol.GATT_OP_STEP_DELAY_MS
        }
        val checkTimeoutIdx = wifiOps.indexOfFirst { it === QingpingGattProtocol.PlannedGattOp.CheckWifiAssocTimeout }
        val histStdIdx = wifiOps.indexOfFirst {
            it is QingpingGattProtocol.PlannedGattOp.WriteChar && it.stepLabel == "wifi_b_hist_std"
        }
        val mqttIdx = wifiOps.indexOfFirst {
            it is QingpingGattProtocol.PlannedGattOp.WriteChar && it.stepLabel.startsWith("wifi_b_mqtt_c")
        }
        assertTrue(assocWaitIdx >= 0 && checkTimeoutIdx == assocWaitIdx + 1)
        assertTrue(histStdIdx > checkTimeoutIdx && mqttIdx > histStdIdx)

        val wifiConfiguredOps = QingpingGattProtocol.planWifiProvisioningOps(
            ssid = "MyHome",
            password = "Pass1234",
            authToken = token,
            epochSec = 1_700_000_000L,
            bindNewToken = false
        )
        val wifiConfiguredWrites = wifiConfiguredOps.filterIsInstance<QingpingGattProtocol.PlannedGattOp.WriteChar>()
        assertFalse(wifiConfiguredWrites.any { it.stepLabel == "wifi_a_1101" })
        assertTrue(wifiConfiguredWrites.any { it.stepLabel == "wifi_a_1102" && it.waitsForAuthConfirmReply && it.redactPayload })
        assertTrue(wifiConfiguredWrites.any { it.stepLabel == "wifi_a_0509" })
        assertTrue(wifiConfiguredWrites.any { it.stepLabel == "wifi_b_0108" })
        assertTrue(wifiConfiguredWrites.any { it.stepLabel == "wifi_b_0107" })
        assertTrue(wifiConfiguredWrites.any { it.stepLabel.startsWith("wifi_b_creds_c") })
        assertTrue(wifiConfiguredOps.any { it === QingpingGattProtocol.PlannedGattOp.CheckWifiAssocTimeout })
        assertTrue(wifiConfiguredWrites.any { it.stepLabel == "wifi_b_hist_std" })
        assertTrue(wifiConfiguredWrites.any { it.stepLabel.startsWith("wifi_b_mqtt_c") })

        val autoOfflineOps = QingpingGattProtocol.planAutoOfflineSetupOps(
            authToken = token,
            epochSec = 1_700_000_000L,
            hasPairBWrite = true
        )
        val offlineWrites = autoOfflineOps.filterIsInstance<QingpingGattProtocol.PlannedGattOp.WriteChar>()
        assertTrue(offlineWrites.any { it.stepLabel == "auto_offline_1101" && it.marksWindowReset1101 && it.redactPayload })
        assertTrue(offlineWrites.any { it.stepLabel == "auto_offline_1102" && it.waitsForAuthConfirmReply && it.redactPayload })
        assertTrue(offlineWrites.any { it.stepLabel == "auto_offline_0509" })
        assertTrue(offlineWrites.any { it.stepLabel == "auto_offline_b_0108" })
        val offlineMqttWrites = offlineWrites.filter { it.stepLabel.startsWith("auto_offline_b_mqtt_c") }
        assertTrue(offlineMqttWrites.isNotEmpty())
        assertTrue(
            offlineMqttWrites.last().expectedReply ==
                QingpingGattProtocol.ExpectedWriteReply.PairBStatusAck(cmd = 0x02, marksSetupAck = true)
        )
        assertTrue(offlineMqttWrites.dropLast(1).all { it.expectedReply == null })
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
        val at24mWrites = at24m.filterIsInstance<QingpingGattProtocol.PlannedGattOp.WriteChar>()
        assertEquals(
            listOf("periodic_24m_bond_1101", "auth_confirm_1102", "rtc_time_sync_0509"),
            at24mWrites.map { it.stepLabel }
        )
        assertTrue(at24mWrites.first().marksWindowReset1101 && at24mWrites.first().redactPayload)
        assertTrue(at24mWrites.first { it.stepLabel == "auth_confirm_1102" }.let { it.waitsForAuthConfirmReply && it.redactPayload })

        val scriptOps = QingpingGattProtocol.planOneShotScriptOps(
            script = "a:1101;a:1102;a:0509;a:0102;b:0108;c:aa;b_ltv:4:hello;b_wifi:Net:Secret;b_hist_std;b_mqtt:1.2.3.4:1883;b_ota:https://fw;wait:1000",
            authToken = token,
            epochSec = 1_700_000_000L
        )
        val scriptWrites = scriptOps.filterIsInstance<QingpingGattProtocol.PlannedGattOp.WriteChar>()
        val cccdPairs = scriptOps.filterIsInstance<QingpingGattProtocol.PlannedGattOp.EnableCccd>().map { it.pair }
        assertEquals(
            listOf(
                QingpingGattProtocol.CharPair.PAIR_A,
                QingpingGattProtocol.CharPair.PAIR_B,
                QingpingGattProtocol.CharPair.PAIR_C
            ),
            cccdPairs
        )
        assertFalse(scriptWrites.any { it.waitsForAuthConfirmReply })
        assertTrue(scriptWrites.first { it.stepLabel == "script_a_1101" }.redactPayload)
        assertTrue(scriptWrites.first { it.stepLabel == "script_a_1102" }.redactPayload)
        assertTrue(scriptWrites.any {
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

    @Test
    fun parseFe95HeaderAndNonFdcdMonitorMatchingIgnoreUnrelatedXiaomiDevices() {
        val cgdn1Fe95 = QingpingBleParser.fromHexString("30 58 3D 0C 43 BC AB 12 34 2D 58 1D BA AB")
        val cgdn1Header = QingpingBleParser.parseFe95Header(cgdn1Fe95)
        assertNotNull(cgdn1Header)
        assertEquals("0x5830", cgdn1Header!!.frameCtrlHex)
        assertEquals(0x0C3D, cgdn1Header.productId)
        assertEquals("0x0C3D", cgdn1Header.productIdHex)
        assertEquals(0x43, cgdn1Header.frameCounter)

        val unrelatedHeader = QingpingBleParser.Fe95MiBeaconHeader(
            frameCtrlHex = "0x5830",
            productId = 0x055B,
            productIdHex = "0x055B",
            frameCounter = 12
        )
        val unknownCgdn1RevHeader = QingpingBleParser.Fe95MiBeaconHeader(
            frameCtrlHex = "0x5830",
            productId = 0x0C3E,
            productIdHex = "0x0C3E",
            frameCounter = 1
        )

        // Unrelated Xiaomi MiBeacon (e.g. LYWSD03MMC) is rejected in every mode.
        for (mode in BleIdentifierMode.entries) {
            assertFalse(BleScanController.isMatchingNonFdcdMonitor(mode, "", unrelatedHeader))
            assertFalse(BleScanController.isMatchingNonFdcdMonitor(mode, "LYWSD03MMC", unrelatedHeader))
        }

        // Accepted CGDN1 MiBeacon PID (0x0C3D) matches even without a local name.
        assertTrue(BleScanController.isMatchingNonFdcdMonitor(BleIdentifierMode.REAL_ONLY, "", cgdn1Header))
        assertTrue(BleScanController.isMatchingNonFdcdMonitor(BleIdentifierMode.TEST_ONLY, "", cgdn1Header))
        assertTrue(BleScanController.isMatchingNonFdcdMonitor(BleIdentifierMode.REAL_AND_TEST, "", cgdn1Header))

        // Unseen CGDN1 revisions still match when their advertised name identifies Qingping.
        assertTrue(BleScanController.isMatchingNonFdcdMonitor(BleIdentifierMode.REAL_ONLY, "Qingping Air Monitor Lite", unknownCgdn1RevHeader))
        assertTrue(BleScanController.isMatchingNonFdcdMonitor(BleIdentifierMode.REAL_AND_TEST, "Qingping Air Monitor Lite", unknownCgdn1RevHeader))
        assertFalse(BleScanController.isMatchingNonFdcdMonitor(BleIdentifierMode.TEST_ONLY, "Qingping Air Monitor Lite", unknownCgdn1RevHeader))

        // Test monitor alias matches only in TEST_ONLY / REAL_AND_TEST modes.
        assertFalse(BleScanController.isMatchingNonFdcdMonitor(BleIdentifierMode.REAL_ONLY, QingpingBleParser.TEST_MONITOR_DEVICE_NAME, null))
        assertTrue(BleScanController.isMatchingNonFdcdMonitor(BleIdentifierMode.TEST_ONLY, QingpingBleParser.TEST_MONITOR_DEVICE_NAME, null))
        assertTrue(BleScanController.isMatchingNonFdcdMonitor(BleIdentifierMode.REAL_AND_TEST, QingpingBleParser.TEST_MONITOR_DEVICE_NAME, null))
        assertTrue(BleScanController.isMatchingNonFdcdMonitor(BleIdentifierMode.TEST_ONLY, QingpingBleParser.TEST_MONITOR_DEVICE_NAME, cgdn1Header))
    }

    @Test
    fun shouldApplyCompanionWakeBoostOnlyTriggersOnColdOrIdleWakes() {
        assertTrue(
            AqlCollectorService.shouldApplyCompanionWakeBoost(
                wasSleepingForAbsentCompanion = true,
                isBleScanning = true,
                collectorState = ExcursionStateMachine.CollectorState.STATIONARY_KNOWN_AP
            )
        )
        assertTrue(
            AqlCollectorService.shouldApplyCompanionWakeBoost(
                wasSleepingForAbsentCompanion = false,
                isBleScanning = false,
                collectorState = ExcursionStateMachine.CollectorState.STATIONARY_KNOWN_AP
            )
        )
        assertTrue(
            AqlCollectorService.shouldApplyCompanionWakeBoost(
                wasSleepingForAbsentCompanion = false,
                isBleScanning = true,
                collectorState = ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE
            )
        )
        assertFalse(
            AqlCollectorService.shouldApplyCompanionWakeBoost(
                wasSleepingForAbsentCompanion = false,
                isBleScanning = true,
                collectorState = ExcursionStateMachine.CollectorState.STATIONARY_KNOWN_AP
            )
        )
        assertFalse(
            AqlCollectorService.shouldApplyCompanionWakeBoost(
                wasSleepingForAbsentCompanion = false,
                isBleScanning = true,
                collectorState = ExcursionStateMachine.CollectorState.FIELD_EXCURSION_ACTIVE
            )
        )
        assertFalse(
            AqlCollectorService.shouldApplyCompanionWakeBoost(
                wasSleepingForAbsentCompanion = false,
                isBleScanning = true,
                collectorState = ExcursionStateMachine.CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED
            )
        )
    }

    @Test
    fun parsePairAStatusNotifyDecodesOkRejectedAndIgnoresOtherFrames() {
        val ok = QingpingGattProtocol.parsePairAStatusNotify("0002", byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x00, 0x00))
        assertNotNull(ok)
        assertEquals(0x02, ok!!.cmd)
        assertEquals(0, ok.statusCode)
        assertTrue(ok.isOk)

        val rejected = QingpingGattProtocol.parsePairAStatusNotify("0002", byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x01, 0x00))
        assertNotNull(rejected)
        assertEquals(0x02, rejected!!.cmd)
        assertEquals(1, rejected.statusCode)
        assertFalse(rejected.isOk)

        val highByteStatus = QingpingGattProtocol.parsePairAStatusNotify("0002", byteArrayOf(0x04, 0xFF.toByte(), 0x01, 0x02, 0x03))
        assertNotNull(highByteStatus)
        assertEquals(0x01, highByteStatus!!.cmd)
        assertEquals(0x0302, highByteStatus.statusCode)
        assertFalse(highByteStatus.isOk)

        assertNull(QingpingGattProtocol.parsePairAStatusNotify("000e", byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x01, 0x00)))
        assertNull(QingpingGattProtocol.parsePairAStatusNotify("0002", byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x01)))
        assertNull(QingpingGattProtocol.parsePairAStatusNotify("0002", byteArrayOf(0x03, 0xFF.toByte(), 0x02, 0x00, 0x00)))
        assertNull(QingpingGattProtocol.parsePairAStatusNotify("0002", byteArrayOf(0x04, 0x01, 0x02, 0x00, 0x00)))

        val pairBOk = QingpingGattProtocol.parsePairBStatusNotify("000e", byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x00, 0x00))
        assertNotNull(pairBOk)
        assertEquals(0x02, pairBOk!!.cmd)
        assertTrue(pairBOk.isOk)
        val pairBAltOk = QingpingGattProtocol.parsePairBStatusNotify("0010", byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x01, 0x00))
        assertNotNull(pairBAltOk)
        assertFalse(pairBAltOk!!.isOk)
        assertNull(QingpingGattProtocol.parsePairBStatusNotify("0002", byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x00, 0x00)))
    }

    @Test
    fun shouldMarkSetupDiscoveryCompleteRequiresCleanUninterruptedCompletion() {
        assertTrue(
            QingpingGattProtocol.shouldMarkSetupDiscoveryComplete(
                servicesDiscoveredOk = true,
                hasRemainingNonWaitOps = false,
                awaitingAuthConfirmReply = false
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldMarkSetupDiscoveryComplete(
                servicesDiscoveredOk = false,
                hasRemainingNonWaitOps = false,
                awaitingAuthConfirmReply = false
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldMarkSetupDiscoveryComplete(
                servicesDiscoveredOk = true,
                hasRemainingNonWaitOps = true,
                awaitingAuthConfirmReply = false
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldMarkSetupDiscoveryComplete(
                servicesDiscoveredOk = true,
                hasRemainingNonWaitOps = false,
                awaitingAuthConfirmReply = true
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldMarkSetupDiscoveryComplete(
                servicesDiscoveredOk = true,
                hasRemainingNonWaitOps = false,
                awaitingAuthConfirmReply = false,
                requiresSetupWrites = true,
                plannedSetupWriteCount = 0
            )
        )
        assertTrue(
            QingpingGattProtocol.shouldMarkSetupDiscoveryComplete(
                servicesDiscoveredOk = true,
                hasRemainingNonWaitOps = false,
                awaitingAuthConfirmReply = false,
                requiresSetupWrites = true,
                plannedSetupWriteCount = 1
            )
        )
        assertTrue(
            QingpingGattProtocol.shouldMarkSetupDiscoveryComplete(
                servicesDiscoveredOk = true,
                hasRemainingNonWaitOps = false,
                awaitingAuthConfirmReply = false,
                requiresSetupWrites = false,
                plannedSetupWriteCount = 0
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldMarkSetupDiscoveryComplete(
                servicesDiscoveredOk = true,
                hasRemainingNonWaitOps = false,
                awaitingAuthConfirmReply = false,
                requiresSetupWrites = true,
                plannedSetupWriteCount = 4,
                requiresSetupAck = true,
                setupAckReceived = false
            )
        )
        assertTrue(
            QingpingGattProtocol.shouldMarkSetupDiscoveryComplete(
                servicesDiscoveredOk = true,
                hasRemainingNonWaitOps = false,
                awaitingAuthConfirmReply = false,
                requiresSetupWrites = true,
                plannedSetupWriteCount = 4,
                requiresSetupAck = true,
                setupAckReceived = true
            )
        )
    }

    @Test
    fun warmupZeroCo2PairingFrameUpdatesModeWhileAssemblerPreservesValidCo2() {
        val assembler = QingpingFrameAssembler(carryForwardWindowMs = 30_000L)
        val provisioned = QingpingBleParser.parseServiceData(
            QingpingBleParser.fromHexString("8824BAAB12342D580104E700A80112040100010013029B02"),
            timestampMs = 1_700_000_000_000L,
            rssiDbm = -55
        )!!
        assertTrue(provisioned.isProvisionedNormalMode)
        assertFalse(provisioned.isWarmupZeroCo2)
        assertEquals(667, assembler.onFrame(provisioned).mergedCo2Ppm)

        val warmupPairing = QingpingBleParser.parseServiceData(
            QingpingBleParser.fromHexString("0A24BAAB12342D580104E700A80112040100010013020000"),
            timestampMs = 1_700_000_002_000L,
            rssiDbm = -55
        )!!
        assertTrue(warmupPairing.isWarmupZeroCo2)
        assertFalse(warmupPairing.isProvisionedNormalMode)
        assertFalse(warmupPairing.isShutdownZeroFrame)
        assertEquals(667, assembler.onFrame(warmupPairing).mergedCo2Ppm)
    }

    @Test
    fun qingpingFrameAssemblerClearDropsCachedMetricsAndDelta() {
        val assembler = QingpingFrameAssembler(carryForwardWindowMs = 30_000L)
        val first = DemoReplayAndSeeder.buildSyntheticCgdn1Frame(
            co2Ppm = 777,
            pm25Ugm3 = 12,
            pm10Ugm3 = 18,
            tempX10 = 231,
            humX10 = 445,
            batteryPct = 80,
            rssiDbm = -55,
            timestampMs = 1_700_000_000_000L
        )!!
        val s1 = assembler.onFrame(first)
        assertEquals(777, s1.mergedCo2Ppm)
        assertNull(s1.interPacketDeltaMs)

        assembler.clear()

        val second = first.copy(timestampMs = 1_700_000_005_000L, co2Ppm = null)
        val s2 = assembler.onFrame(second)
        assertNull(s2.interPacketDeltaMs)
        assertEquals(0, s2.mergedCo2Ppm)
    }

    @Test
    fun authTokenHelpersGenerateRandomTokensNormalizeMacsAndValidateHex() {
        val tok1 = ServicePreferences.generateRandomAuthToken()
        val tok2 = ServicePreferences.generateRandomAuthToken()
        assertEquals(ServicePreferences.AUTH_TOKEN_BYTE_LENGTH, tok1.size)
        assertEquals(ServicePreferences.AUTH_TOKEN_BYTE_LENGTH, tok2.size)
        assertFalse(tok1.contentEquals(tok2))

        val encoded = ServicePreferences.encodeAuthTokenHex(tok1)
        assertEquals(32, encoded.length)
        assertArrayEquals(tok1, ServicePreferences.parseAuthTokenHex(encoded))
        assertArrayEquals(tok1, ServicePreferences.parseAuthTokenHex("  ${encoded.uppercase()}  "))
        assertNull(ServicePreferences.parseAuthTokenHex(null))
        assertNull(ServicePreferences.parseAuthTokenHex(""))
        assertNull(ServicePreferences.parseAuthTokenHex(encoded.dropLast(2)))
        assertNull(ServicePreferences.parseAuthTokenHex("${encoded.dropLast(1)}z"))
        assertNull(ServicePreferences.parseAuthTokenHex("-1${encoded.drop(2)}"))
        assertNull(ServicePreferences.parseAuthTokenHex("+1${encoded.drop(2)}"))

        assertEquals("582D3412ABBC", ServicePreferences.normalizeAuthTokenMac("58:2d:34:12:ab:bc"))
        assertEquals("582D3412ABBC", ServicePreferences.normalizeAuthTokenMac("58-2D-34 12:ab:bc"))
        assertNull(ServicePreferences.normalizeAuthTokenMac(null))
        assertNull(ServicePreferences.normalizeAuthTokenMac("58:2D:34:12:AB"))
        assertNull(ServicePreferences.normalizeAuthTokenMac("58:2D:34:12:AB:ZZ"))
        assertEquals("auth_token_hex_582D3412ABBC", ServicePreferences.authTokenPrefKeyForMac("58:2d:34:12:ab:bc"))
        assertNull(ServicePreferences.authTokenPrefKeyForMac("invalid"))
    }

    @Test
    fun pairingTokenCommitAndScriptDetectionFollowProtocolRules() {
        assertTrue(QingpingGattProtocol.scriptIncludesAuthInit("a:1101;wait:600;a:1102"))
        assertTrue(QingpingGattProtocol.scriptIncludesAuthInit("  A:1101 ; b:0108"))
        assertFalse(QingpingGattProtocol.scriptIncludesAuthInit("a:1102;b:0108"))
        assertFalse(QingpingGattProtocol.scriptIncludesAuthInit("a:110100;b:0108"))
        assertFalse(QingpingGattProtocol.scriptIncludesAuthInit(""))

        val bondOk = QingpingGattProtocol.PairAStatusNotify(cmd = 0x01, statusCode = 0)
        val authOk = QingpingGattProtocol.PairAStatusNotify(cmd = 0x02, statusCode = 0)
        val bondFail = QingpingGattProtocol.PairAStatusNotify(cmd = 0x01, statusCode = 1)
        val authFail = QingpingGattProtocol.PairAStatusNotify(cmd = 0x02, statusCode = 1)
        val syncOk = QingpingGattProtocol.PairAStatusNotify(cmd = 0x09, statusCode = 0)

        assertTrue(QingpingGattProtocol.shouldCommitPendingPairingToken(bondOk, hasPendingPairingToken = true))
        assertTrue(QingpingGattProtocol.shouldCommitPendingPairingToken(authOk, hasPendingPairingToken = true))
        assertFalse(QingpingGattProtocol.shouldCommitPendingPairingToken(bondFail, hasPendingPairingToken = true))
        assertFalse(QingpingGattProtocol.shouldCommitPendingPairingToken(authFail, hasPendingPairingToken = true))
        assertFalse(QingpingGattProtocol.shouldCommitPendingPairingToken(syncOk, hasPendingPairingToken = true))
        assertFalse(QingpingGattProtocol.shouldCommitPendingPairingToken(bondOk, hasPendingPairingToken = false))
        assertFalse(QingpingGattProtocol.shouldCommitPendingPairingToken(null, hasPendingPairingToken = true))
    }

    @Test
    fun resolveWifiSessionAuthPlanUsesSavedTokenOnlyInProvisionedMode() {
        val saved = ByteArray(ServicePreferences.AUTH_TOKEN_BYTE_LENGTH) { (it + 7).toByte() }

        val configuredWithSaved = QingpingGattProtocol.resolveWifiSessionAuthPlan(
            isProvisionedNormalMode = true,
            savedToken = saved
        )
        assertTrue(configuredWithSaved is QingpingGattProtocol.WifiSessionAuthPlan.UseSavedToken)
        assertArrayEquals(saved, (configuredWithSaved as QingpingGattProtocol.WifiSessionAuthPlan.UseSavedToken).token)

        val configuredMissing = QingpingGattProtocol.resolveWifiSessionAuthPlan(
            isProvisionedNormalMode = true,
            savedToken = null
        )
        assertTrue(configuredMissing === QingpingGattProtocol.WifiSessionAuthPlan.MissingSavedTokenInProvisionedMode)

        assertTrue(
            QingpingGattProtocol.resolveWifiSessionAuthPlan(isProvisionedNormalMode = false, savedToken = saved) ===
                QingpingGattProtocol.WifiSessionAuthPlan.BindNewToken
        )
        assertTrue(
            QingpingGattProtocol.resolveWifiSessionAuthPlan(isProvisionedNormalMode = false, savedToken = null) ===
                QingpingGattProtocol.WifiSessionAuthPlan.BindNewToken
        )
        assertTrue(
            QingpingGattProtocol.resolveWifiSessionAuthPlan(isProvisionedNormalMode = null, savedToken = saved) ===
                QingpingGattProtocol.WifiSessionAuthPlan.UnknownMonitorMode
        )
        assertTrue(
            QingpingGattProtocol.resolveWifiSessionAuthPlan(isProvisionedNormalMode = null, savedToken = null) ===
                QingpingGattProtocol.WifiSessionAuthPlan.UnknownMonitorMode
        )
    }

    @Test
    fun allZero0x88RestartPacketUpdatesProvisionedModeWithoutOverwritingMetrics() {
        val allZero0x88 = QingpingBleParser.parseServiceData(
            QingpingBleParser.fromHexString("8824BAAB12342D5801040000000012040000000013020000"),
            timestampMs = 1_700_000_002_000L,
            rssiDbm = -55
        )!!
        assertTrue(allZero0x88.isAllZeroMetrics)
        assertTrue(allZero0x88.isProvisionedNormalMode)
        assertFalse(allZero0x88.isShutdownZeroFrame)
        assertFalse(allZero0x88.isWarmupZeroCo2)
        assertFalse(allZero0x88.hasEnvironmentalMetrics)

        val assembler = QingpingFrameAssembler(carryForwardWindowMs = 30_000L)
        val live0x88 = QingpingBleParser.parseServiceData(
            QingpingBleParser.fromHexString("8824BAAB12342D580104E700A80112040500070013029B02"),
            timestampMs = 1_700_000_000_000L,
            rssiDbm = -55
        )!!
        assembler.onFrame(live0x88)
        val afterRestart = assembler.onFrame(allZero0x88)
        assertEquals(23.1f, afterRestart.mergedTemperatureC, 0.01f)
        assertEquals(42.4f, afterRestart.mergedHumidityPct, 0.01f)
        assertEquals(5, afterRestart.mergedPm25Ugm3)
        assertEquals(7, afterRestart.mergedPm10Ugm3)
        assertEquals(667, afterRestart.mergedCo2Ppm)

        val shutdown0x08 = QingpingBleParser.parseServiceData(
            QingpingBleParser.fromHexString("0824BAAB12342D5801040000000012040000000013020000"),
            timestampMs = 1_700_000_004_000L,
            rssiDbm = -55
        )!!
        assertTrue(shutdown0x08.isAllZeroMetrics)
        assertTrue(shutdown0x08.isShutdownZeroFrame)
        assertFalse(shutdown0x08.isProvisionedNormalMode)
    }

    @Test
    fun shouldRetryExplicitSessionDisconnectHandlesPreConnectAndStaleLinkDrops() {
        // Pre-connect (!connectedOk) retries for Wi-Fi, OTA, and one-shot scripts below maxConnectAttempts.
        assertTrue(
            QingpingGattProtocol.shouldRetryExplicitSessionDisconnect(
                connectedOk = false,
                isOtaSession = false,
                isWifiSession = true,
                hasPendingOneShotScript = false,
                hasWrittenTerminalCommand = false,
                connectAttempt = 1,
                maxConnectAttempts = 5
            )
        )
        assertTrue(
            QingpingGattProtocol.shouldRetryExplicitSessionDisconnect(
                connectedOk = false,
                isOtaSession = true,
                isWifiSession = false,
                hasPendingOneShotScript = false,
                hasWrittenTerminalCommand = false,
                connectAttempt = 4,
                maxConnectAttempts = 5
            )
        )
        assertTrue(
            QingpingGattProtocol.shouldRetryExplicitSessionDisconnect(
                connectedOk = false,
                isOtaSession = false,
                isWifiSession = false,
                hasPendingOneShotScript = true,
                hasWrittenTerminalCommand = false,
                connectAttempt = 1,
                maxConnectAttempts = 5
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldRetryExplicitSessionDisconnect(
                connectedOk = false,
                isOtaSession = false,
                isWifiSession = true,
                hasPendingOneShotScript = false,
                hasWrittenTerminalCommand = false,
                connectAttempt = 5,
                maxConnectAttempts = 5
            )
        )

        // Post-connect stale-link drops retry for Wi-Fi, OTA, and one-shot scripts before a terminal write is sent.
        assertTrue(
            QingpingGattProtocol.shouldRetryExplicitSessionDisconnect(
                connectedOk = true,
                isOtaSession = false,
                isWifiSession = true,
                hasPendingOneShotScript = false,
                hasWrittenTerminalCommand = false,
                connectAttempt = 1,
                maxConnectAttempts = 5
            )
        )
        assertTrue(
            QingpingGattProtocol.shouldRetryExplicitSessionDisconnect(
                connectedOk = true,
                isOtaSession = true,
                isWifiSession = false,
                hasPendingOneShotScript = false,
                hasWrittenTerminalCommand = false,
                connectAttempt = 1,
                maxConnectAttempts = 5
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldRetryExplicitSessionDisconnect(
                connectedOk = true,
                isOtaSession = false,
                isWifiSession = true,
                hasPendingOneShotScript = false,
                hasWrittenTerminalCommand = true,
                connectAttempt = 1,
                maxConnectAttempts = 5
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldRetryExplicitSessionDisconnect(
                connectedOk = true,
                isOtaSession = true,
                isWifiSession = false,
                hasPendingOneShotScript = false,
                hasWrittenTerminalCommand = true,
                connectAttempt = 1,
                maxConnectAttempts = 5
            )
        )
        assertTrue(
            QingpingGattProtocol.shouldRetryExplicitSessionDisconnect(
                connectedOk = true,
                isOtaSession = false,
                isWifiSession = false,
                hasPendingOneShotScript = true,
                hasWrittenTerminalCommand = false,
                connectAttempt = 1,
                maxConnectAttempts = 5
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldRetryExplicitSessionDisconnect(
                connectedOk = true,
                isOtaSession = false,
                isWifiSession = false,
                hasPendingOneShotScript = true,
                hasWrittenTerminalCommand = true,
                connectAttempt = 1,
                maxConnectAttempts = 5
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldRetryExplicitSessionDisconnect(
                connectedOk = true,
                isOtaSession = false,
                isWifiSession = false,
                hasPendingOneShotScript = false,
                hasWrittenTerminalCommand = false,
                connectAttempt = 1,
                maxConnectAttempts = 5
            )
        )
    }

    @Test
    fun shouldRetryIncompleteExplicitDiscoveryRetriesTransientMissingServicesUntilExhausted() {
        // Wi-Fi retries on non-zero GATT status or missing service/Pair A/Pair B.
        assertTrue(
            QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                isOtaSession = false,
                isWifiSession = true,
                gattStatus = 133,
                hasQingpingService = true,
                hasPairAWrite = true,
                hasPairBWrite = true,
                connectAttempt = 1,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS
            )
        )
        assertTrue(
            QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                isOtaSession = false,
                isWifiSession = true,
                gattStatus = 0,
                hasQingpingService = false,
                hasPairAWrite = true,
                hasPairBWrite = true,
                connectAttempt = 1,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS
            )
        )
        assertTrue(
            QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                isOtaSession = false,
                isWifiSession = true,
                gattStatus = 0,
                hasQingpingService = true,
                hasPairAWrite = false,
                hasPairBWrite = true,
                connectAttempt = 1,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS
            )
        )
        assertTrue(
            QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                isOtaSession = false,
                isWifiSession = true,
                gattStatus = 0,
                hasQingpingService = true,
                hasPairAWrite = true,
                hasPairBWrite = false,
                connectAttempt = 7,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS
            )
        )

        // OTA retries on non-zero status, missing service, or missing Pair B, but not solely missing Pair A.
        assertTrue(
            QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                isOtaSession = true,
                isWifiSession = false,
                gattStatus = 133,
                hasQingpingService = true,
                hasPairAWrite = true,
                hasPairBWrite = true,
                connectAttempt = 1,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS
            )
        )
        assertTrue(
            QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                isOtaSession = true,
                isWifiSession = false,
                gattStatus = 0,
                hasQingpingService = false,
                hasPairAWrite = false,
                hasPairBWrite = false,
                connectAttempt = 1,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS
            )
        )
        assertTrue(
            QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                isOtaSession = true,
                isWifiSession = false,
                gattStatus = 0,
                hasQingpingService = true,
                hasPairAWrite = true,
                hasPairBWrite = false,
                connectAttempt = 1,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                isOtaSession = true,
                isWifiSession = false,
                gattStatus = 0,
                hasQingpingService = true,
                hasPairAWrite = false,
                hasPairBWrite = true,
                connectAttempt = 1,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS
            )
        )

        // Stops when retries are exhausted, session is neither Wi-Fi nor OTA, or discovery is complete.
        assertFalse(
            QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                isOtaSession = false,
                isWifiSession = true,
                gattStatus = 0,
                hasQingpingService = false,
                hasPairAWrite = false,
                hasPairBWrite = false,
                connectAttempt = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                isOtaSession = false,
                isWifiSession = false,
                gattStatus = 133,
                hasQingpingService = false,
                hasPairAWrite = false,
                hasPairBWrite = false,
                connectAttempt = 1,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS
            )
        )
        assertTrue(
            QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                isOtaSession = false,
                isWifiSession = false,
                gattStatus = 0,
                hasQingpingService = false,
                hasPairAWrite = false,
                hasPairBWrite = false,
                connectAttempt = 1,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS,
                isOneShotScript = true
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                isOtaSession = false,
                isWifiSession = false,
                gattStatus = 0,
                hasQingpingService = true,
                hasPairAWrite = false,
                hasPairBWrite = false,
                connectAttempt = 1,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS,
                isOneShotScript = true
            )
        )
        assertFalse(
            QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                isOtaSession = false,
                isWifiSession = true,
                gattStatus = 0,
                hasQingpingService = true,
                hasPairAWrite = true,
                hasPairBWrite = true,
                connectAttempt = 1,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS
            )
        )
    }

    @Test
    fun computeScanStartThrottleDelayEnforcesSlidingWindowBudget() {
        val recent = ArrayDeque<Long>()
        val t0 = 100_000L

        // First 4 starts within 31 s are allowed immediately.
        assertEquals(0L, BleScanController.computeScanStartThrottleDelayMs(recent, t0))
        recent.addLast(t0)
        assertEquals(0L, BleScanController.computeScanStartThrottleDelayMs(recent, t0 + 1_000L))
        recent.addLast(t0 + 1_000L)
        assertEquals(0L, BleScanController.computeScanStartThrottleDelayMs(recent, t0 + 2_000L))
        recent.addLast(t0 + 2_000L)
        assertEquals(0L, BleScanController.computeScanStartThrottleDelayMs(recent, t0 + 3_000L))
        recent.addLast(t0 + 3_000L)

        // 5th start within 31 s is deferred until the oldest entry ages out.
        assertEquals(21_000L, BleScanController.computeScanStartThrottleDelayMs(recent, t0 + 10_000L))
        assertEquals(4, recent.size)

        // Once the oldest start expires (>= 31 s old), it is pruned and a new start is allowed immediately.
        assertEquals(0L, BleScanController.computeScanStartThrottleDelayMs(recent, t0 + 31_000L))
        assertEquals(3, recent.size)

        // Non-monotonic timestamp anomaly is clamped safely into [1, windowMs].
        recent.addLast(t0 + 31_000L)
        assertEquals(
            BleScanController.SCAN_START_THROTTLE_WINDOW_MS,
            BleScanController.computeScanStartThrottleDelayMs(recent, t0 - 5_000L)
        )
    }

    @Test
    fun decideScanResyncActionDeferringForcedSyncWhenThrottled() {
        assertEquals(
            BleScanController.ScanResyncAction.NO_CHANGE,
            BleScanController.decideScanResyncAction(
                isScanning = false,
                isSleeping = false,
                configChanged = true,
                force = true,
                msSinceLastScanStart = 20_000L,
                minSwitchIntervalMs = 10_000L,
                throttleDelayMs = 0L
            )
        )
        assertEquals(
            BleScanController.ScanResyncAction.NO_CHANGE,
            BleScanController.decideScanResyncAction(
                isScanning = true,
                isSleeping = true,
                configChanged = true,
                force = true,
                msSinceLastScanStart = 20_000L,
                minSwitchIntervalMs = 10_000L,
                throttleDelayMs = 0L
            )
        )
        assertEquals(
            BleScanController.ScanResyncAction.NO_CHANGE,
            BleScanController.decideScanResyncAction(
                isScanning = true,
                isSleeping = false,
                configChanged = false,
                force = true,
                msSinceLastScanStart = 20_000L,
                minSwitchIntervalMs = 10_000L,
                throttleDelayMs = 0L
            )
        )
        assertEquals(
            BleScanController.ScanResyncAction.SKIP_MIN_INTERVAL,
            BleScanController.decideScanResyncAction(
                isScanning = true,
                isSleeping = false,
                configChanged = true,
                force = false,
                msSinceLastScanStart = 5_000L,
                minSwitchIntervalMs = 10_000L,
                throttleDelayMs = 0L
            )
        )
        // Forced sync skips MIN_SCAN_MODE_SWITCH_INTERVAL_MS when budget allows.
        assertEquals(
            BleScanController.ScanResyncAction.RESTART_NOW,
            BleScanController.decideScanResyncAction(
                isScanning = true,
                isSleeping = false,
                configChanged = true,
                force = true,
                msSinceLastScanStart = 500L,
                minSwitchIntervalMs = 10_000L,
                throttleDelayMs = 0L
            )
        )
        // Forced sync still defers when out of scan-start budget so a working scan is never stopped.
        assertEquals(
            BleScanController.ScanResyncAction.DEFER_FOR_THROTTLE,
            BleScanController.decideScanResyncAction(
                isScanning = true,
                isSleeping = false,
                configChanged = true,
                force = true,
                msSinceLastScanStart = 20_000L,
                minSwitchIntervalMs = 10_000L,
                throttleDelayMs = 12_000L
            )
        )
    }

    @Test
    fun decideOnScanFailedActionHandlesExpectedUnexpectedAndStoppedCallbacks() {
        // Queued callbacks arriving after stopBleScan() must be ignored.
        assertEquals(
            BleScanController.ScanFailedAction.IGNORE_STOPPED,
            BleScanController.decideOnScanFailedAction(
                errorCode = BleScanController.SCAN_FAILED_ALREADY_STARTED,
                isScanning = false,
                confirmState = BleScanController.ScanConfirmState.AWAITING_PROBE_ANSWER
            )
        )
        // Expected ALREADY_STARTED answer during the confirmation probe marks the scan confirmed.
        assertEquals(
            BleScanController.ScanFailedAction.CONFIRM_RUNNING,
            BleScanController.decideOnScanFailedAction(
                errorCode = BleScanController.SCAN_FAILED_ALREADY_STARTED,
                isScanning = true,
                confirmState = BleScanController.ScanConfirmState.AWAITING_PROBE_ANSWER
            )
        )
        // Unexpected ALREADY_STARTED outside a probe still restarts as a failure.
        assertEquals(
            BleScanController.ScanFailedAction.TREAT_AS_FAILURE,
            BleScanController.decideOnScanFailedAction(
                errorCode = BleScanController.SCAN_FAILED_ALREADY_STARTED,
                isScanning = true,
                confirmState = BleScanController.ScanConfirmState.CONFIRMED
            )
        )
        assertEquals(
            BleScanController.ScanFailedAction.TREAT_AS_FAILURE,
            BleScanController.decideOnScanFailedAction(
                errorCode = BleScanController.SCAN_FAILED_ALREADY_STARTED,
                isScanning = true,
                confirmState = BleScanController.ScanConfirmState.PENDING_PROBE
            )
        )
        // Any other error code during a probe is treated as a real failure.
        assertEquals(
            BleScanController.ScanFailedAction.TREAT_AS_FAILURE,
            BleScanController.decideOnScanFailedAction(
                errorCode = 2,
                isScanning = true,
                confirmState = BleScanController.ScanConfirmState.AWAITING_PROBE_ANSWER
            )
        )
    }

    @Test
    fun removeRefusedScanStartDropsOnlyMatchingTimestampAndFreesBudget() {
        assertEquals(10_000L, BleScanController.SCAN_REFUSED_RETRY_DELAY_MS)
        val t0 = 100_000L
        val recent = ArrayDeque<Long>().apply {
            addLast(t0)
            addLast(t0 + 1_000L)
            addLast(t0 + 2_000L)
            addLast(t0 + 3_000L)
        }
        assertTrue(BleScanController.computeScanStartThrottleDelayMs(recent, t0 + 4_000L) > 0L)

        // Null or missing/already-pruned timestamp leaves history untouched.
        assertFalse(BleScanController.removeRefusedScanStart(recent, null))
        assertFalse(BleScanController.removeRefusedScanStart(recent, t0 + 9_999L))
        assertEquals(4, recent.size)

        // Removing the refused start drops only that timestamp and frees its throttle slot.
        assertTrue(BleScanController.removeRefusedScanStart(recent, t0 + 3_000L))
        assertEquals(listOf(t0, t0 + 1_000L, t0 + 2_000L), recent.toList())
        assertEquals(0L, BleScanController.computeScanStartThrottleDelayMs(recent, t0 + 4_000L))
    }
}
