package io.github.androidaql

import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.service.GattSessionStateMachine
import io.github.androidaql.service.GattSessionStateMachine.DiscoveredCapabilities
import io.github.androidaql.service.GattSessionStateMachine.Effect
import io.github.androidaql.service.GattSessionStateMachine.MonitorContext
import io.github.androidaql.service.GattSessionStateMachine.Phase
import io.github.androidaql.service.GattSessionStateMachine.TimerKind
import io.github.androidaql.service.QingpingGattProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GattSessionStateMachineTest {

    private class Harness(
        tokenSeed: Byte = 0x11,
        var ctx: MonitorContext = MonitorContext(
            devConfig = AqlCollectorService.DevKeepAliveConfig(
                configEpoch = 1,
                strategy = AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP,
                intervalSec = 210,
                retryCooldownSec = 15
            ),
            isProvisionedNormalMode = true,
            isBtHomeV2 = false,
            lastSampledFrameTimestampMs = 1_000_000L,
            isSleepingForAbsentCompanion = false
        ),
        var savedToken: ByteArray? = ByteArray(16) { 0x5A }
    ) {
        private var nextSeed = tokenSeed.toInt()
        val sm = GattSessionStateMachine(
            generateRandomAuthToken = {
                val b = (nextSeed++ and 0xFF).toByte()
                ByteArray(16) { b }
            }
        )
        var nowMs: Long = 1_000_000L
        val allEffects = mutableListOf<Effect>()
        val scheduledTimers = mutableMapOf<TimerKind, Pair<Int, Long>>() // kind -> (sessionId, fireAtMs)
        var currentSessionId: Int = -1
        var currentSessionMac: String = MAC
        var currentSessionCfgEpoch: Int = 1
        var scanStopped = false

        val events: List<Effect.LogHwEvent>
            get() = allEffects.filterIsInstance<Effect.LogHwEvent>()

        val writes: List<Effect.WriteChar>
            get() = allEffects.filterIsInstance<Effect.WriteChar>()

        val savedTokens: List<Effect.SaveAuthToken>
            get() = allEffects.filterIsInstance<Effect.SaveAuthToken>()

        fun record(effects: List<Effect>) {
            allEffects.addAll(effects)
            for (e in effects) {
                when (e) {
                    is Effect.ConnectGatt -> {
                        currentSessionId = e.sessionId
                        currentSessionMac = e.mac
                        currentSessionCfgEpoch = e.cfgEpoch
                    }
                    is Effect.ScheduleTimer -> scheduledTimers[e.kind] = e.sessionId to (nowMs + e.delayMs)
                    is Effect.CancelTimer -> scheduledTimers.remove(e.kind)
                    Effect.CancelAllTimers -> scheduledTimers.clear()
                    Effect.StopBleScan -> scanStopped = true
                    Effect.StartBleScan -> scanStopped = false
                    is Effect.SaveAuthToken -> savedToken = e.token
                    else -> Unit
                }
            }
        }

        fun fireTimer(kind: TimerKind): List<Effect> {
            val entry = scheduledTimers.remove(kind) ?: error("No timer scheduled for $kind")
            nowMs = maxOf(nowMs, entry.second)
            return sm.onTimerFired(kind, entry.first, ctx, nowMs).also { record(it) }
        }

        fun connectAndDiscover(caps: DiscoveredCapabilities = fullCaps()): Int {
            val sid = currentSessionId
            record(sm.onConnected(sid, currentSessionMac, currentSessionCfgEpoch, 0, nowMs))
            record(sm.onServicesDiscovered(sid, caps, savedToken, ctx, nowMs))
            return sid
        }

        fun pumpOpsUntilPausedOrDone(
            autoAckAuth: Boolean = true,
            autoAckPairB: Boolean = autoAckAuth,
            maxSteps: Int = 50
        ) {
            repeat(maxSteps) {
                if (sm.phase == Phase.AWAITING_AUTH_CONFIRM && autoAckAuth) {
                    record(
                        sm.onCharNotify(
                            currentSessionId,
                            currentSessionMac,
                            PAIR_A_NOTIFY_UUID,
                            byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x00, 0x00),
                            ctx.isSleepingForAbsentCompanion,
                            nowMs
                        )
                    )
                }
                if (sm.phase == Phase.AWAITING_REPLY && autoAckPairB) {
                    record(
                        sm.onCharNotify(
                            currentSessionId,
                            currentSessionMac,
                            PAIR_B_NOTIFY_UUID,
                            byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x00, 0x00),
                            ctx.isSleepingForAbsentCompanion,
                            nowMs
                        )
                    )
                }
                if (TimerKind.OP_STEP in scheduledTimers) {
                    fireTimer(TimerKind.OP_STEP)
                } else {
                    return
                }
            }
        }

        fun eventsNamed(name: String): List<Effect.LogHwEvent> = events.filter { it.event == name }
    }

    @Test
    fun stalePostSetupDeadLinkRetriesInTwoSecondsAndSucceedsWithSingleWifiStatus() {
        val h = Harness()
        h.sm.queueWifiCredentials("HomeNet", "Secret123")
        h.record(h.sm.triggerImmediateKeepAlivePoke("adb_wifi_config", MAC, h.ctx, h.nowMs))
        val firstSid = h.currentSessionId
        assertEquals(Phase.CONNECTING, h.sm.phase)

        // Link connects on dying post-setup ACL handle, then drops before wifi_b_creds.
        h.record(h.sm.onConnected(firstSid, MAC, h.currentSessionCfgEpoch, 0, h.nowMs))
        h.nowMs += 500L
        h.record(h.sm.onDisconnected(firstSid, MAC, h.currentSessionCfgEpoch, 147, false, h.nowMs))
        assertEquals(Phase.WAITING_RETRY, h.sm.phase)
        assertTrue(h.eventsNamed("DEV_WIFI_CONFIG_STATUS").isEmpty())
        assertEquals(1, h.eventsNamed("GATT_SESSION_SUMMARY").size)
        val reconnectEntry = h.scheduledTimers[TimerKind.RECONNECT]
        assertNotNull(reconnectEntry)
        assertEquals(h.nowMs + QingpingGattProtocol.EXPLICIT_RETRY_DELAY_MS, reconnectEntry!!.second)

        // Retry fires and completes Wi-Fi association.
        h.fireTimer(TimerKind.RECONNECT)
        val retrySid = h.currentSessionId
        assertTrue(retrySid > firstSid)
        h.connectAndDiscover()
        repeat(20) {
            if (h.sm.phase == Phase.AWAITING_AUTH_CONFIRM) {
                h.record(
                    h.sm.onCharNotify(
                        retrySid,
                        MAC,
                        PAIR_A_NOTIFY_UUID,
                        byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x00, 0x00),
                        false,
                        h.nowMs
                    )
                )
            }
            if (h.writes.any { it.sessionId == retrySid && it.op.stepLabel.startsWith("wifi_b_creds") }) {
                return@repeat
            }
            h.fireTimer(TimerKind.OP_STEP)
        }
        assertTrue(h.writes.any { it.sessionId == retrySid && it.op.stepLabel.startsWith("wifi_b_creds") })

        h.record(h.sm.onCharNotify(retrySid, MAC, PAIR_B_NOTIFY_UUID, byteArrayOf(0x02, 0x01, 0x01), false, h.nowMs))
        h.pumpOpsUntilPausedOrDone(autoAckAuth = true)
        h.record(h.sm.onDisconnected(retrySid, MAC, h.currentSessionCfgEpoch, 19, false, h.nowMs + 100L))
        val wifiEvents = h.eventsNamed("DEV_WIFI_CONFIG_STATUS")
        assertEquals(1, wifiEvents.size)
        assertEquals(true, wifiEvents.single().fields["connected"])
        assertEquals(Phase.IDLE, h.sm.phase)
    }

    @Test
    fun wifiRequestPreemptingAutoSetupWaitsOneSecondAndRetriesIncompleteDiscovery() {
        val h = Harness(
            ctx = MonitorContext(
                devConfig = AqlCollectorService.DevKeepAliveConfig(
                    configEpoch = 2,
                    strategy = AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP,
                    intervalSec = 210,
                    retryCooldownSec = 15
                ),
                isProvisionedNormalMode = false,
                isBtHomeV2 = false,
                lastSampledFrameTimestampMs = 1_000_000L,
                isSleepingForAbsentCompanion = false
            )
        )
        // Auto-setup starts and is mid-discovery.
        h.record(h.sm.onFdcdUnprovisionedHeard(MAC, h.nowMs, h.ctx, h.nowMs))
        val autoSid = h.currentSessionId
        h.record(h.sm.onConnected(autoSid, MAC, h.currentSessionCfgEpoch, 0, h.nowMs))
        assertEquals(Phase.DISCOVERING, h.sm.phase)

        // Explicit Wi-Fi request preempts auto-setup with a 1s settle wait.
        h.sm.queueWifiCredentials("LabNet", "Pw123456")
        h.nowMs += 600L
        h.record(h.sm.triggerImmediateKeepAlivePoke("adb_wifi_config", MAC, h.ctx, h.nowMs))
        assertEquals(Phase.PREEMPT_SETTLING, h.sm.phase)
        assertEquals(h.nowMs + QingpingGattProtocol.EXPLICIT_PREEMPT_SETTLE_DELAY_MS, h.scheduledTimers[TimerKind.RECONNECT]!!.second)

        // First explicit attempt sees incomplete discovery (0 services) and retries cleanly without setup_error.
        h.fireTimer(TimerKind.RECONNECT)
        val wifiSid1 = h.connectAndDiscover(incompleteCaps())
        assertEquals(Phase.WAITING_RETRY, h.sm.phase)
        assertTrue(h.eventsNamed("DEV_GATT_SCRIPT_ERROR").isEmpty())
        assertTrue(h.eventsNamed("DEV_WIFI_CONFIG_STATUS").isEmpty())
        assertEquals(1, h.eventsNamed("GATT_SERVICES_DISCOVERED").size)

        // Second attempt discovers full services and succeeds.
        h.fireTimer(TimerKind.RECONNECT)
        val wifiSid2 = h.connectAndDiscover(fullCaps())
        assertTrue(wifiSid2 > wifiSid1)
        h.pumpOpsUntilPausedOrDone(autoAckAuth = true)
        assertTrue(h.writes.any { it.sessionId == wifiSid2 && it.op.stepLabel.startsWith("wifi_b_creds") })
        assertTrue(h.eventsNamed("DEV_GATT_SCRIPT_ERROR").isEmpty())
    }

    @Test
    fun exhaustingIncompleteDiscoveryRetriesEmitsSingleSetupErrorAndResumesScan() {
        val h = Harness()
        h.sm.queueWifiCredentials("HomeNet", "Secret123")
        h.record(h.sm.triggerImmediateKeepAlivePoke("adb_wifi_config", MAC, h.ctx, h.nowMs))

        repeat(QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS - 1) {
            h.connectAndDiscover(incompleteCaps())
            assertEquals(Phase.WAITING_RETRY, h.sm.phase)
            h.fireTimer(TimerKind.RECONNECT)
        }

        h.connectAndDiscover(incompleteCaps())
        assertEquals(Phase.IDLE, h.sm.phase)
        assertFalse(h.scanStopped)
        assertEquals(1, h.eventsNamed("DEV_GATT_SCRIPT_ERROR").size)
        val wifiEvents = h.eventsNamed("DEV_WIFI_CONFIG_STATUS")
        assertEquals(1, wifiEvents.size)
        assertEquals(false, wifiEvents.single().fields["connected"])
        assertEquals("setup_error", wifiEvents.single().fields["reason"])
    }

    @Test
    fun postCredentialDisconnectDoesNotRetryAndLogsTerminalDisconnectedOnce() {
        val h = Harness()
        h.sm.queueWifiCredentials("HomeNet", "Secret123")
        h.record(h.sm.triggerImmediateKeepAlivePoke("adb_wifi_config", MAC, h.ctx, h.nowMs))
        val sid = h.connectAndDiscover()

        // Step until wifi_b_creds is written.
        repeat(20) {
            if (h.sm.phase == Phase.AWAITING_AUTH_CONFIRM) {
                h.record(h.sm.onCharNotify(sid, MAC, PAIR_A_NOTIFY_UUID, byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x00, 0x00), false, h.nowMs))
            }
            if (h.writes.any { it.op.marksTerminalExplicitWrite }) return@repeat
            h.fireTimer(TimerKind.OP_STEP)
        }
        assertTrue(h.writes.any { it.op.marksTerminalExplicitWrite })

        h.record(h.sm.onDisconnected(sid, MAC, h.currentSessionCfgEpoch, 147, false, h.nowMs + 200L))
        assertEquals(Phase.IDLE, h.sm.phase)
        assertNull(h.scheduledTimers[TimerKind.RECONNECT])
        val wifiEvents = h.eventsNamed("DEV_WIFI_CONFIG_STATUS")
        assertEquals(1, wifiEvents.size)
        assertEquals("disconnected", wifiEvents.single().fields["reason"])
        assertEquals(147, wifiEvents.single().fields["status"])
        assertEquals(1, h.eventsNamed("GATT_SESSION_SUMMARY").size)
    }

    @Test
    fun wifiAssociationTimeoutStillSendsHistAndMqttAndSuppressesDuplicateDisconnectStatus() {
        val h = Harness()
        h.sm.queueWifiCredentials("HomeNet", "WrongPw")
        h.record(h.sm.triggerImmediateKeepAlivePoke("adb_wifi_config", MAC, h.ctx, h.nowMs))
        val sid = h.connectAndDiscover()
        h.pumpOpsUntilPausedOrDone(autoAckAuth = true)

        val wifiEventsBeforeDrop = h.eventsNamed("DEV_WIFI_CONFIG_STATUS")
        assertEquals(1, wifiEventsBeforeDrop.size)
        assertEquals("timeout", wifiEventsBeforeDrop.single().fields["reason"])
        assertTrue(h.writes.any { it.op.stepLabel == "wifi_b_hist_std" })
        assertTrue(h.writes.any { it.op.stepLabel.startsWith("wifi_b_mqtt") })

        h.record(h.sm.onDisconnected(sid, MAC, h.currentSessionCfgEpoch, 19, false, h.nowMs + 200L))
        assertEquals(1, h.eventsNamed("DEV_WIFI_CONFIG_STATUS").size)
    }

    @Test
    fun pairingTokenIsSavedOnlyOnPairAOkAckNeverOnWriteOrRejection() {
        val h = Harness(
            ctx = MonitorContext(
                devConfig = AqlCollectorService.DevKeepAliveConfig(
                    configEpoch = 3,
                    strategy = AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP
                ),
                isProvisionedNormalMode = false,
                isBtHomeV2 = false,
                lastSampledFrameTimestampMs = 1_000_000L,
                isSleepingForAbsentCompanion = false
            ),
            savedToken = null
        )
        h.record(h.sm.onFdcdUnprovisionedHeard(MAC, h.nowMs, h.ctx, h.nowMs))
        val sid1 = h.connectAndDiscover()
        h.pumpOpsUntilPausedOrDone(autoAckAuth = false)
        assertEquals(Phase.AWAITING_AUTH_CONFIRM, h.sm.phase)
        assertTrue(h.savedTokens.isEmpty())

        // Rejection must never commit the token.
        h.record(h.sm.onCharNotify(sid1, MAC, PAIR_A_NOTIFY_UUID, byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x01, 0x00), false, h.nowMs))
        assertTrue(h.savedTokens.isEmpty())
        assertEquals(Phase.IDLE, h.sm.phase)

        // Next pairing attempt commits only when 04 FF 01 00 00 arrives.
        h.nowMs += 20_000L
        h.record(h.sm.onFdcdUnprovisionedHeard(MAC, h.nowMs, h.ctx, h.nowMs))
        val sid2 = h.connectAndDiscover()
        h.pumpOpsUntilPausedOrDone(autoAckAuth = false)
        assertTrue(h.savedTokens.isEmpty())
        h.record(h.sm.onCharNotify(sid2, MAC, PAIR_A_NOTIFY_UUID, byteArrayOf(0x04, 0xFF.toByte(), 0x01, 0x00, 0x00), false, h.nowMs))
        assertEquals(1, h.savedTokens.size)
        assertEquals(MAC, h.savedTokens.single().mac)
        assertArrayEquals(ByteArray(16) { 0x12 }, h.savedTokens.single().token)
    }

    @Test
    fun authRejectionAndAuthTimeoutAbortWithoutRetryingOrLatchingDiscovery() {
        // Rejection branch (Wi-Fi in 0x88)
        val h1 = Harness()
        h1.sm.queueWifiCredentials("HomeNet", "Secret123")
        h1.record(h1.sm.triggerImmediateKeepAlivePoke("adb_wifi_config", MAC, h1.ctx, h1.nowMs))
        val sid1 = h1.connectAndDiscover()
        h1.pumpOpsUntilPausedOrDone(autoAckAuth = false)
        h1.record(h1.sm.onCharNotify(sid1, MAC, PAIR_A_NOTIFY_UUID, byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x01, 0x00), false, h1.nowMs))
        assertEquals(Phase.IDLE, h1.sm.phase)
        assertFalse(h1.scanStopped)
        assertNull(h1.scheduledTimers[TimerKind.RECONNECT])
        assertEquals(1, h1.eventsNamed("GATT_AUTH_REJECTED").size)
        assertEquals("auth_rejected", h1.eventsNamed("DEV_WIFI_CONFIG_STATUS").single().fields["reason"])
        assertTrue(h1.sm.needsActiveUnprovisionedGattDiscovery(h1.ctx.copy(isProvisionedNormalMode = false)))

        // Timeout branch (OTA in 0x88)
        val h2 = Harness()
        h2.sm.queueOtaUpgrade("http://192.168.1.10/fw.crc.bin")
        h2.record(h2.sm.triggerImmediateKeepAlivePoke("adb_ota_upgrade", MAC, h2.ctx, h2.nowMs))
        h2.connectAndDiscover()
        h2.pumpOpsUntilPausedOrDone(autoAckAuth = false)
        assertEquals(Phase.AWAITING_AUTH_CONFIRM, h2.sm.phase)
        h2.fireTimer(TimerKind.AUTH_TIMEOUT)
        assertEquals(Phase.IDLE, h2.sm.phase)
        assertFalse(h2.sm.isOtaUpgradeInFlight)
        assertFalse(h2.scanStopped)
        assertNull(h2.scheduledTimers[TimerKind.RECONNECT])
        assertEquals(1, h2.eventsNamed("GATT_AUTH_TIMEOUT").size)
        assertEquals("timeout", h2.eventsNamed("DEV_OTA_STATUS").single().fields["state"])
    }

    @Test
    fun offWifi0x88DropToPairingReTriggersAutoOfflineSetupAfterCooldown() {
        val h = Harness(savedToken = null)
        h.sm.queueWifiCredentials("HomeNet", "Secret123")
        h.record(h.sm.triggerImmediateKeepAlivePoke("adb_wifi_config", MAC, h.ctx, h.nowMs))
        h.connectAndDiscover()
        assertEquals(Phase.IDLE, h.sm.phase)
        assertEquals("no_saved_token", h.eventsNamed("DEV_WIFI_CONFIG_STATUS").single().fields["reason"])

        // Off-Wi-Fi monitor drops back to 0x0A; after retry cooldown auto-setup kicks in.
        h.ctx = h.ctx.copy(isProvisionedNormalMode = false)
        h.sm.onUnprovisionedModeEntered()
        h.nowMs += 16_000L
        h.record(h.sm.onFdcdUnprovisionedHeard(MAC, h.nowMs, h.ctx, h.nowMs))
        assertEquals(Phase.CONNECTING, h.sm.phase)
        h.connectAndDiscover()
        h.pumpOpsUntilPausedOrDone(autoAckAuth = true)
        assertTrue(h.writes.any { it.op.stepLabel == "auto_offline_1101" })
        assertTrue(h.writes.any { it.op.stepLabel.startsWith("auto_offline_b_mqtt") })
    }

    @Test
    fun autoSetupCannotInterruptPendingReconnectAndResetCancelsAllTimers() {
        val h = Harness()
        h.sm.queueWifiCredentials("HomeNet", "Secret123")
        h.record(h.sm.triggerImmediateKeepAlivePoke("adb_wifi_config", MAC, h.ctx, h.nowMs))
        val sid = h.currentSessionId
        h.record(h.sm.onDisconnected(sid, MAC, h.currentSessionCfgEpoch, 147, false, h.nowMs + 100L))
        assertEquals(Phase.WAITING_RETRY, h.sm.phase)
        assertTrue(h.sm.hasActiveGattSession())

        // Auto-setup attempt during retry wait must be ignored.
        val unprovCtx = h.ctx.copy(isProvisionedNormalMode = false)
        assertTrue(h.sm.onFdcdUnprovisionedHeard(MAC, h.nowMs + 20_000L, unprovCtx, h.nowMs + 20_000L).isEmpty())
        assertEquals(Phase.WAITING_RETRY, h.sm.phase)

        // Reset clears all timers and renders stale RECONNECT timer firings no-ops.
        val savedReconnect = h.scheduledTimers[TimerKind.RECONNECT]!!
        h.record(h.sm.resetSessionState())
        assertEquals(Phase.IDLE, h.sm.phase)
        assertFalse(h.sm.hasActiveGattOrPendingOps())
        assertTrue(h.scheduledTimers.isEmpty())
        assertTrue(h.sm.onTimerFired(TimerKind.RECONNECT, savedReconnect.first, unprovCtx, h.nowMs + 30_000L).isEmpty())
        assertEquals(Phase.IDLE, h.sm.phase)
    }

    @Test
    fun noBleDeviceSeenClearsQueuedCredentialsAndLogsFailureEvents() {
        val h = Harness()
        h.sm.queueWifiCredentials("HomeNet", "Secret123")
        h.record(h.sm.triggerImmediateKeepAlivePoke("adb_wifi_config", null, h.ctx, h.nowMs))
        assertFalse(h.sm.hasActiveGattOrPendingOps())
        val wifiEvent = h.eventsNamed("DEV_WIFI_CONFIG_STATUS").single()
        assertEquals(false, wifiEvent.fields["connected"])
        assertEquals("no_ble_device_seen", wifiEvent.fields["reason"])

        h.sm.queueOtaUpgrade("http://192.168.1.10/fw.crc.bin")
        assertTrue(h.sm.isOtaUpgradeInFlight)
        h.record(h.sm.triggerImmediateKeepAlivePoke("adb_ota_upgrade", null, h.ctx, h.nowMs))
        assertFalse(h.sm.isOtaUpgradeInFlight)
        assertFalse(h.sm.hasActiveGattOrPendingOps())
        assertEquals("no_ble_device_seen", h.eventsNamed("DEV_OTA_REFUSED").single().fields["reason"])
    }

    @Test
    fun otaLifecycleProgressCompleteRejectedAndWatchdogTimeout() {
        // Happy path: progress refreshes 60s watchdog, complete reads 0x2A26 and schedules 2s close.
        val h1 = Harness()
        h1.sm.queueOtaUpgrade("http://192.168.1.10/fw.crc.bin")
        h1.record(h1.sm.triggerImmediateKeepAlivePoke("adb_ota_upgrade", MAC, h1.ctx, h1.nowMs))
        val sid1 = h1.connectAndDiscover()
        h1.pumpOpsUntilPausedOrDone(autoAckAuth = true)
        assertEquals(Phase.AWAITING_OTA_REPLIES, h1.sm.phase)
        assertTrue(h1.sm.isOtaUpgradeInFlight)
        assertNotNull(h1.scheduledTimers[TimerKind.OTA_WATCHDOG])

        h1.nowMs += 3_000L
        h1.record(h1.sm.onCharNotify(sid1, MAC, PAIR_B_NOTIFY_UUID, byteArrayOf(0x02, 0x03, 0x05), false, h1.nowMs))
        assertEquals(h1.nowMs + 60_000L, h1.scheduledTimers[TimerKind.OTA_WATCHDOG]!!.second)

        h1.nowMs += 10_000L
        val completeEffects = h1.sm.onCharNotify(sid1, MAC, PAIR_B_NOTIFY_UUID, byteArrayOf(0x02, 0x03, 0x64), false, h1.nowMs)
        h1.record(completeEffects)
        assertFalse(h1.sm.isOtaUpgradeInFlight)
        assertEquals(Phase.POST_OTA_COMPLETE_DELAY, h1.sm.phase)
        assertTrue(completeEffects.any { it is Effect.ReadFirmwareRevision })
        assertNull(h1.scheduledTimers[TimerKind.OTA_WATCHDOG])
        assertNotNull(h1.scheduledTimers[TimerKind.OTA_COMPLETE_CLOSE])

        h1.fireTimer(TimerKind.OTA_COMPLETE_CLOSE)
        assertEquals(Phase.IDLE, h1.sm.phase)
        assertEquals(1, h1.eventsNamed("GATT_SESSION_SUMMARY").size)

        // Rejected (02 03 FA) path.
        val h2 = Harness()
        h2.sm.queueOtaUpgrade("http://192.168.1.10/fw.crc.bin")
        h2.record(h2.sm.triggerImmediateKeepAlivePoke("adb_ota_upgrade", MAC, h2.ctx, h2.nowMs))
        val sid2 = h2.connectAndDiscover()
        h2.pumpOpsUntilPausedOrDone(autoAckAuth = true)
        h2.record(h2.sm.onCharNotify(sid2, MAC, PAIR_B_NOTIFY_UUID, byteArrayOf(0x02, 0x03, 0xFA.toByte()), false, h2.nowMs))
        assertEquals(Phase.IDLE, h2.sm.phase)
        assertFalse(h2.sm.isOtaUpgradeInFlight)
        assertFalse(h2.scanStopped)
        assertEquals("rejected", h2.eventsNamed("DEV_OTA_STATUS").single().fields["state"])

        // 60s watchdog timeout path.
        val h3 = Harness()
        h3.sm.queueOtaUpgrade("http://192.168.1.10/fw.crc.bin")
        h3.record(h3.sm.triggerImmediateKeepAlivePoke("adb_ota_upgrade", MAC, h3.ctx, h3.nowMs))
        h3.connectAndDiscover()
        h3.pumpOpsUntilPausedOrDone(autoAckAuth = true)
        h3.fireTimer(TimerKind.OTA_WATCHDOG)
        assertEquals(Phase.IDLE, h3.sm.phase)
        assertFalse(h3.sm.isOtaUpgradeInFlight)
        assertFalse(h3.scanStopped)
        assertEquals("timeout", h3.eventsNamed("DEV_OTA_STATUS").single().fields["state"])
    }

    @Test
    fun lateCallbacksFromPreviousSessionDoNotAffectCurrentSessionAndPreserveOldMetadata() {
        val h = Harness()
        val oldMac = "58:2D:34:00:00:01"
        val oldEpoch = 7
        val newMac = "58:2D:34:00:00:02"
        val newEpoch = 8

        h.ctx = h.ctx.copy(devConfig = h.ctx.devConfig.copy(configEpoch = oldEpoch))
        h.record(h.sm.triggerImmediateKeepAlivePoke("manual_poke", oldMac, h.ctx, h.nowMs))
        val oldSid = h.currentSessionId

        h.ctx = h.ctx.copy(devConfig = h.ctx.devConfig.copy(configEpoch = newEpoch))
        h.record(h.sm.triggerImmediateKeepAlivePoke("manual_poke", newMac, h.ctx, h.nowMs + 100L))
        assertEquals(Phase.CONNECTING, h.sm.phase)
        val newSid = h.currentSessionId
        assertTrue(newSid > oldSid)

        // Late disconnect, read, and notify from the old session must preserve old mac/cfg_epoch
        // and leave the current session completely intact.
        h.record(h.sm.onDisconnected(oldSid, oldMac, oldEpoch, 19, false, h.nowMs + 200L))
        h.record(h.sm.onCharRead(oldSid, oldMac, PAIR_A_NOTIFY_UUID, byteArrayOf(0x41), 0))
        h.record(h.sm.onCharNotify(oldSid, oldMac, PAIR_A_NOTIFY_UUID, byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x01, 0x00), false, h.nowMs + 210L))
        assertEquals(Phase.CONNECTING, h.sm.phase)
        assertTrue(h.sm.hasActiveGattSession())

        val lateConn = h.eventsNamed("GATT_CONNECTION_STATE").single()
        assertEquals(oldSid, lateConn.fields["session_id"])
        assertEquals(oldMac, lateConn.fields["mac"])
        assertEquals(oldEpoch, lateConn.fields["cfg_epoch"])
        assertEquals(oldMac, h.eventsNamed("GATT_CHAR_READ").single().fields["mac"])
        assertEquals(oldMac, h.eventsNamed("GATT_CHAR_NOTIFY").single().fields["mac"])
    }

    @Test
    fun normalAutoSetupCompletionResumesScanAndLatchesDiscoveryAgainstImmediateRepeat() {
        val h = Harness(
            ctx = MonitorContext(
                devConfig = AqlCollectorService.DevKeepAliveConfig(
                    configEpoch = 4,
                    strategy = AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP,
                    intervalSec = 210,
                    retryCooldownSec = 15
                ),
                isProvisionedNormalMode = false,
                isBtHomeV2 = false,
                lastSampledFrameTimestampMs = 1_000_000L,
                isSleepingForAbsentCompanion = false
            )
        )
        h.record(h.sm.onFdcdUnprovisionedHeard(MAC, h.nowMs, h.ctx, h.nowMs))
        h.connectAndDiscover()
        h.pumpOpsUntilPausedOrDone(autoAckAuth = true)
        assertEquals(Phase.POST_OPS_DISCONNECT_DELAY, h.sm.phase)

        val closeEffects = h.fireTimer(TimerKind.POST_OPS_CLOSE)
        assertEquals(Phase.IDLE, h.sm.phase)
        assertTrue(closeEffects.any { it is Effect.StartBleScan })
        assertFalse(h.scanStopped)
        assertFalse(h.sm.needsActiveUnprovisionedGattDiscovery(h.ctx))

        // Subsequent unprovisioned advert past retryCooldownSec must not immediately repeat setup.
        h.nowMs += 30_000L
        assertTrue(h.sm.onFdcdUnprovisionedHeard(MAC, h.nowMs, h.ctx, h.nowMs).isEmpty())
        assertEquals(Phase.IDLE, h.sm.phase)
    }

    @Test
    fun periodicKeepAliveRespectsConfiguredInterval() {
        val h = Harness(
            ctx = MonitorContext(
                devConfig = AqlCollectorService.DevKeepAliveConfig(
                    configEpoch = 5,
                    strategy = AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509,
                    intervalSec = 210,
                    retryCooldownSec = 15
                ),
                isProvisionedNormalMode = false,
                isBtHomeV2 = false,
                lastSampledFrameTimestampMs = 1_000_000L,
                isSleepingForAbsentCompanion = false
            )
        )
        h.record(h.sm.onFdcdUnprovisionedHeard(MAC, h.nowMs, h.ctx, h.nowMs))
        h.connectAndDiscover()
        h.pumpOpsUntilPausedOrDone(autoAckAuth = true)
        h.fireTimer(TimerKind.POST_OPS_CLOSE)
        assertEquals(Phase.IDLE, h.sm.phase)

        // Before intervalSec (210 s), manageGattMode must stay idle.
        h.nowMs += 100_000L
        h.ctx = h.ctx.copy(lastSampledFrameTimestampMs = h.nowMs)
        assertTrue(h.sm.manageGattMode(MAC, h.ctx, h.nowMs).isEmpty())
        assertEquals(Phase.IDLE, h.sm.phase)

        // Once intervalSec has elapsed, manageGattMode initiates a new keep-alive session.
        h.nowMs += 115_000L
        h.ctx = h.ctx.copy(lastSampledFrameTimestampMs = h.nowMs)
        val effects = h.sm.manageGattMode(MAC, h.ctx, h.nowMs)
        h.record(effects)
        assertEquals(Phase.CONNECTING, h.sm.phase)
        assertTrue(effects.any { it is Effect.ConnectGatt })
    }

    @Test
    fun otaInProvisionedModeWithoutSavedTokenIsRefusedImmediatelyWithoutRetrying() {
        val h = Harness(savedToken = null)
        h.sm.queueOtaUpgrade("http://192.168.1.10/fw.crc.bin")
        h.record(h.sm.triggerImmediateKeepAlivePoke("adb_ota_upgrade", MAC, h.ctx, h.nowMs))
        h.connectAndDiscover()

        assertEquals(Phase.IDLE, h.sm.phase)
        assertFalse(h.sm.isOtaUpgradeInFlight)
        assertNull(h.scheduledTimers[TimerKind.RECONNECT])
        assertEquals(1, h.eventsNamed("DEV_GATT_SCRIPT_ERROR").size)
        val otaEvent = h.eventsNamed("DEV_OTA_STATUS").single()
        assertEquals("error", otaEvent.fields["state"])
        assertTrue((otaEvent.fields["error"] as String).contains("No saved auth token"))
    }

    @Test
    fun connectAndDiscoverTimeoutsRetryExplicitAndRecoverAutoSessions() {
        // Explicit Wi-Fi retries on CONNECT_TIMEOUT and DISCOVER_TIMEOUT.
        val h1 = Harness()
        h1.sm.queueWifiCredentials("HomeNet", "Secret123")
        h1.record(h1.sm.triggerImmediateKeepAlivePoke("adb_wifi_config", MAC, h1.ctx, h1.nowMs))
        assertEquals(Phase.CONNECTING, h1.sm.phase)
        assertNotNull(h1.scheduledTimers[TimerKind.CONNECT_TIMEOUT])
        h1.fireTimer(TimerKind.CONNECT_TIMEOUT)
        assertEquals(Phase.WAITING_RETRY, h1.sm.phase)
        assertTrue(h1.eventsNamed("DEV_WIFI_CONFIG_STATUS").isEmpty())

        h1.fireTimer(TimerKind.RECONNECT)
        val sid2 = h1.currentSessionId
        h1.record(h1.sm.onConnected(sid2, MAC, h1.currentSessionCfgEpoch, 0, h1.nowMs))
        assertEquals(Phase.DISCOVERING, h1.sm.phase)
        assertNull(h1.scheduledTimers[TimerKind.CONNECT_TIMEOUT])
        assertNotNull(h1.scheduledTimers[TimerKind.DISCOVER_TIMEOUT])
        h1.fireTimer(TimerKind.DISCOVER_TIMEOUT)
        assertEquals(Phase.WAITING_RETRY, h1.sm.phase)
        assertTrue(h1.eventsNamed("DEV_WIFI_CONFIG_STATUS").isEmpty())

        // Auto-setup finishes cleanly back to IDLE and resumes scan on CONNECT_TIMEOUT.
        val h2 = Harness(
            ctx = MonitorContext(
                devConfig = AqlCollectorService.DevKeepAliveConfig(
                    configEpoch = 6,
                    strategy = AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP
                ),
                isProvisionedNormalMode = false,
                isBtHomeV2 = false,
                lastSampledFrameTimestampMs = 1_000_000L,
                isSleepingForAbsentCompanion = false
            )
        )
        h2.record(h2.sm.onFdcdUnprovisionedHeard(MAC, h2.nowMs, h2.ctx, h2.nowMs))
        assertEquals(Phase.CONNECTING, h2.sm.phase)
        val timeoutEffects = h2.fireTimer(TimerKind.CONNECT_TIMEOUT)
        assertEquals(Phase.IDLE, h2.sm.phase)
        assertTrue(timeoutEffects.any { it is Effect.StartBleScan })
        assertFalse(h2.sm.hasActiveGattSession())
    }

    @Test
    fun manualGattInspectionPlansStrategyOpsAndHoldsLinkOpen() {
        val h = Harness(
            ctx = MonitorContext(
                devConfig = AqlCollectorService.DevKeepAliveConfig(
                    configEpoch = 9,
                    strategy = AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP
                ),
                isProvisionedNormalMode = false,
                isBtHomeV2 = false,
                lastSampledFrameTimestampMs = 1_000_000L,
                isSleepingForAbsentCompanion = false
            )
        )
        h.record(h.sm.triggerManualGattInspection(MAC, h.ctx, h.nowMs))
        h.connectAndDiscover()
        h.pumpOpsUntilPausedOrDone(autoAckAuth = true)

        assertEquals(Phase.HELD_OPEN, h.sm.phase)
        assertTrue(h.writes.any { it.op.stepLabel == "auto_offline_1101" })
        assertTrue(h.writes.any { it.op.stepLabel.startsWith("auto_offline_b_mqtt") })
        assertNull(h.scheduledTimers[TimerKind.POST_OPS_CLOSE])
        assertTrue(h.sm.hasActiveGattSession())
    }

    @Test
    fun oneShotScriptRetriesPreWriteDropStopsAfterFirstWriteAndLogsErrorIfExhausted() {
        // Pre-write drop retries cleanly and succeeds on retry.
        val h1 = Harness()
        h1.sm.queueOneShotGattScript("a:0509;b:0108")
        h1.record(h1.sm.triggerImmediateKeepAlivePoke("adb_gatt_script", MAC, h1.ctx, h1.nowMs))
        val sid1 = h1.currentSessionId
        h1.record(h1.sm.onConnected(sid1, MAC, h1.currentSessionCfgEpoch, 0, h1.nowMs))
        h1.record(h1.sm.onDisconnected(sid1, MAC, h1.currentSessionCfgEpoch, 147, false, h1.nowMs + 100L))
        assertEquals(Phase.WAITING_RETRY, h1.sm.phase)
        assertTrue(h1.eventsNamed("DEV_GATT_SCRIPT_ERROR").isEmpty())

        h1.fireTimer(TimerKind.RECONNECT)
        val sid2 = h1.connectAndDiscover()
        repeat(10) {
            if (h1.writes.any { it.sessionId == sid2 }) return@repeat
            h1.fireTimer(TimerKind.OP_STEP)
        }
        assertTrue(h1.writes.any { it.sessionId == sid2 })

        // Post-write drop must NOT retry.
        h1.record(h1.sm.onDisconnected(sid2, MAC, h1.currentSessionCfgEpoch, 147, false, h1.nowMs + 100L))
        assertEquals(Phase.IDLE, h1.sm.phase)
        assertNull(h1.scheduledTimers[TimerKind.RECONNECT])
        assertTrue(h1.eventsNamed("DEV_GATT_SCRIPT_ERROR").isEmpty())

        // Exhausting retries before any write emits DEV_GATT_SCRIPT_ERROR once.
        val h2 = Harness()
        h2.sm.queueOneShotGattScript("a:0509")
        h2.record(h2.sm.triggerImmediateKeepAlivePoke("adb_gatt_script", MAC, h2.ctx, h2.nowMs))
        repeat(QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS - 1) {
            h2.connectAndDiscover(incompleteCaps())
            assertEquals(Phase.WAITING_RETRY, h2.sm.phase)
            h2.fireTimer(TimerKind.RECONNECT)
        }
        h2.connectAndDiscover(incompleteCaps())
        assertEquals(Phase.IDLE, h2.sm.phase)
        assertEquals(1, h2.eventsNamed("DEV_GATT_SCRIPT_ERROR").size)
    }

    @Test
    fun wifiSessionKindToStringRedactsPassword() {
        val kind = GattSessionStateMachine.SessionKind.Wifi("HomeNet", "TopSecretPw!")
        val rendered = kind.toString()
        assertFalse(rendered.contains("TopSecretPw!"))
        assertTrue(rendered.contains("<redacted>"))
        assertTrue(rendered.contains("HomeNet"))
    }

    @Test
    fun linkLostAfterB0108DuringAutoSetupDoesNotLatchDiscoveryAndRetriesAfterCooldown() {
        val h = Harness(
            ctx = MonitorContext(
                devConfig = AqlCollectorService.DevKeepAliveConfig(
                    configEpoch = 10,
                    strategy = AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP,
                    intervalSec = 210,
                    retryCooldownSec = 5
                ),
                isProvisionedNormalMode = false,
                isBtHomeV2 = false,
                lastSampledFrameTimestampMs = 1_000_000L,
                isSleepingForAbsentCompanion = false
            ),
            savedToken = null
        )
        h.record(h.sm.onFdcdUnprovisionedHeard(MAC, h.nowMs, h.ctx, h.nowMs))
        val sid = h.connectAndDiscover()
        // ACK Pair A 11 02, do NOT ACK Pair B b_mqtt (link died after b:0108).
        h.pumpOpsUntilPausedOrDone(autoAckAuth = true, autoAckPairB = false)
        assertEquals(Phase.AWAITING_REPLY, h.sm.phase)
        assertTrue(h.writes.any { it.op.stepLabel.startsWith("auto_offline_b_mqtt") })

        // Link drops with status 147 before any 04 FF 02 00 00 ACK on Pair B.
        h.nowMs += 1_500L
        h.record(h.sm.onDisconnected(sid, MAC, h.currentSessionCfgEpoch, 147, false, h.nowMs))
        assertEquals(Phase.IDLE, h.sm.phase)
        assertTrue(h.sm.needsActiveUnprovisionedGattDiscovery(h.ctx))

        // After retryCooldownSec (5 s), NOT 210 s, auto-setup tries again!
        h.nowMs += 6_000L
        h.record(h.sm.onFdcdUnprovisionedHeard(MAC, h.nowMs, h.ctx, h.nowMs))
        assertEquals(Phase.CONNECTING, h.sm.phase)
    }

    @Test
    fun autoSetupPairBMqttReplyTimeoutDoesNotLatchDiscoveryAndRetriesAfterCooldown() {
        val h = Harness(
            ctx = MonitorContext(
                devConfig = AqlCollectorService.DevKeepAliveConfig(
                    configEpoch = 11,
                    strategy = AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP,
                    intervalSec = 210,
                    retryCooldownSec = 5
                ),
                isProvisionedNormalMode = false,
                isBtHomeV2 = false,
                lastSampledFrameTimestampMs = 1_000_000L,
                isSleepingForAbsentCompanion = false
            ),
            savedToken = null
        )
        h.record(h.sm.onFdcdUnprovisionedHeard(MAC, h.nowMs, h.ctx, h.nowMs))
        h.connectAndDiscover()
        h.pumpOpsUntilPausedOrDone(autoAckAuth = true, autoAckPairB = false)
        assertEquals(Phase.AWAITING_REPLY, h.sm.phase)

        val effects = h.fireTimer(TimerKind.REPLY_TIMEOUT)
        assertEquals(Phase.IDLE, h.sm.phase)
        assertTrue(effects.any { it is Effect.StartBleScan })
        assertTrue(h.sm.needsActiveUnprovisionedGattDiscovery(h.ctx))

        h.nowMs += 6_000L
        h.record(h.sm.onFdcdUnprovisionedHeard(MAC, h.nowMs, h.ctx, h.nowMs))
        assertEquals(Phase.CONNECTING, h.sm.phase)
    }

    @Test
    fun autoSetupWithRefusedPairBMqttDoesNotLatchDiscovery() {
        val h = Harness(
            ctx = MonitorContext(
                devConfig = AqlCollectorService.DevKeepAliveConfig(
                    configEpoch = 12,
                    strategy = AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP,
                    intervalSec = 210,
                    retryCooldownSec = 5
                ),
                isProvisionedNormalMode = false,
                isBtHomeV2 = false,
                lastSampledFrameTimestampMs = 1_000_000L,
                isSleepingForAbsentCompanion = false
            ),
            savedToken = null
        )
        h.record(h.sm.onFdcdUnprovisionedHeard(MAC, h.nowMs, h.ctx, h.nowMs))
        val sid = h.connectAndDiscover()
        h.pumpOpsUntilPausedOrDone(autoAckAuth = true, autoAckPairB = false)
        assertEquals(Phase.AWAITING_REPLY, h.sm.phase)

        // Pair B refuses b_mqtt with 04 FF 02 01 00; setup must NOT be latched complete.
        h.record(h.sm.onCharNotify(sid, MAC, PAIR_B_NOTIFY_UUID, byteArrayOf(0x04, 0xFF.toByte(), 0x02, 0x01, 0x00), false, h.nowMs))
        h.pumpOpsUntilPausedOrDone(autoAckAuth = true, autoAckPairB = false)
        h.fireTimer(TimerKind.POST_OPS_CLOSE)
        assertEquals(Phase.IDLE, h.sm.phase)
        assertTrue(h.sm.needsActiveUnprovisionedGattDiscovery(h.ctx))

        h.nowMs += 6_000L
        h.record(h.sm.onFdcdUnprovisionedHeard(MAC, h.nowMs, h.ctx, h.nowMs))
        assertEquals(Phase.CONNECTING, h.sm.phase)
    }

    @Test
    fun connectDiscoverAndReplyTimeoutsLogGattTimeoutEvent() {
        val h1 = Harness()
        h1.sm.queueWifiCredentials("HomeNet", "Secret123")
        h1.record(h1.sm.triggerImmediateKeepAlivePoke("adb_wifi_config", MAC, h1.ctx, h1.nowMs))
        h1.fireTimer(TimerKind.CONNECT_TIMEOUT)
        h1.fireTimer(TimerKind.RECONNECT)
        val sid2 = h1.currentSessionId
        h1.record(h1.sm.onConnected(sid2, MAC, h1.currentSessionCfgEpoch, 0, h1.nowMs))
        h1.fireTimer(TimerKind.DISCOVER_TIMEOUT)
        val steps = h1.eventsNamed("GATT_TIMEOUT").map { it.fields["step"] }
        assertEquals(listOf("connect", "discover"), steps)

        val h2 = Harness(
            ctx = MonitorContext(
                devConfig = AqlCollectorService.DevKeepAliveConfig(
                    configEpoch = 13,
                    strategy = AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP
                ),
                isProvisionedNormalMode = false,
                isBtHomeV2 = false,
                lastSampledFrameTimestampMs = 1_000_000L,
                isSleepingForAbsentCompanion = false
            )
        )
        h2.record(h2.sm.onFdcdUnprovisionedHeard(MAC, h2.nowMs, h2.ctx, h2.nowMs))
        h2.connectAndDiscover()
        h2.pumpOpsUntilPausedOrDone(autoAckAuth = true, autoAckPairB = false)
        h2.fireTimer(TimerKind.REPLY_TIMEOUT)
        val replyTimeout = h2.eventsNamed("GATT_TIMEOUT").single()
        assertEquals("pair_b_reply", replyTimeout.fields["step"])
    }

    @Test
    fun connectTimeoutIsScheduledBeforeConnectGattEffect() {
        val h = Harness()
        val effects = h.sm.triggerImmediateKeepAlivePoke("manual_poke", MAC, h.ctx, h.nowMs)
        val timerIdx = effects.indexOfFirst { it is Effect.ScheduleTimer && it.kind == TimerKind.CONNECT_TIMEOUT }
        val connectIdx = effects.indexOfFirst { it is Effect.ConnectGatt }
        assertTrue(timerIdx >= 0 && connectIdx > timerIdx)
    }

    @Test
    fun manualPokeSupersedingWaitingWifiRequestLogsSupersededStatus() {
        val h = Harness()
        h.sm.queueWifiCredentials("HomeNet", "Secret123")
        h.record(h.sm.triggerImmediateKeepAlivePoke("adb_wifi_config", MAC, h.ctx, h.nowMs))
        val sid = h.currentSessionId
        h.record(h.sm.onDisconnected(sid, MAC, h.currentSessionCfgEpoch, 147, false, h.nowMs + 100L))
        assertEquals(Phase.WAITING_RETRY, h.sm.phase)

        h.record(h.sm.triggerImmediateKeepAlivePoke("manual_poke", MAC, h.ctx, h.nowMs + 200L))
        val wifiEvent = h.eventsNamed("DEV_WIFI_CONFIG_STATUS").single()
        assertEquals(false, wifiEvent.fields["connected"])
        assertEquals("superseded", wifiEvent.fields["reason"])
    }

    @Test
    fun manualPokeDuringPostOtaCompleteDelayDoesNotLogSuperseded() {
        val h = Harness()
        h.sm.queueOtaUpgrade("http://192.168.1.10/fw.crc.bin")
        h.record(h.sm.triggerImmediateKeepAlivePoke("adb_ota_upgrade", MAC, h.ctx, h.nowMs))
        val sid = h.connectAndDiscover()
        h.pumpOpsUntilPausedOrDone(autoAckAuth = true)
        h.record(h.sm.onCharNotify(sid, MAC, PAIR_B_NOTIFY_UUID, byteArrayOf(0x02, 0x03, 0x64), false, h.nowMs))
        assertEquals(Phase.POST_OTA_COMPLETE_DELAY, h.sm.phase)

        h.record(h.sm.triggerImmediateKeepAlivePoke("manual_poke", MAC, h.ctx, h.nowMs + 500L))
        val otaStates = h.eventsNamed("DEV_OTA_STATUS").map { it.fields["state"] }
        assertEquals(listOf("complete"), otaStates)
    }

    @Test
    fun reconnectSchedulerEnforcesCooldownsIntervalsAndSignalGapReset() {
        val scheduler = io.github.androidaql.service.GattReconnectScheduler()
        val cfg = AqlCollectorService.DevKeepAliveConfig(
            configEpoch = 1,
            strategy = AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509,
            intervalSec = 210,
            retryCooldownSec = 15
        )
        val unprov = MonitorContext(
            devConfig = cfg,
            isProvisionedNormalMode = false,
            isBtHomeV2 = false,
            lastSampledFrameTimestampMs = 1_000_000L,
            isSleepingForAbsentCompanion = false
        )
        assertTrue(scheduler.shouldConnectOnFdcdUnprovisionedHeard(MAC, 1_000_000L, unprov, false, false, 1_000_000L))
        scheduler.onSessionAttemptStarted(1_000_000L)
        assertFalse(scheduler.shouldConnectOnFdcdUnprovisionedHeard(MAC, 1_010_000L, unprov, false, false, 1_010_000L))
        assertTrue(scheduler.shouldConnectOnFdcdUnprovisionedHeard(MAC, 1_015_000L, unprov, false, false, 1_015_000L))

        scheduler.onSessionFinished(setupComplete = true, connectedOk = true, nowMs = 1_020_000L)
        assertFalse(scheduler.needsActiveUnprovisionedGattDiscovery(unprov))
        assertFalse(
            scheduler.shouldConnectPeriodicKeepAlive(
                MAC,
                unprov.copy(lastSampledFrameTimestampMs = 1_100_000L),
                false,
                false,
                1_100_000L
            )
        )
        assertTrue(
            scheduler.shouldConnectPeriodicKeepAlive(
                MAC,
                unprov.copy(lastSampledFrameTimestampMs = 1_230_000L),
                false,
                false,
                1_230_000L
            )
        )

        // Signal gap > 90 s re-arms initial discovery.
        scheduler.onSignalGapCheck(
            io.github.androidaql.engine.ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE,
            hasActiveSession = false,
            nowMs = 1_200_000L
        )
        assertTrue(scheduler.needsActiveUnprovisionedGattDiscovery(unprov))
    }

    companion object {
        private const val MAC = "58:2D:34:12:AB:BC"
        private const val PAIR_A_NOTIFY_UUID = "00000002-0000-1000-8000-00805f9b34fb"
        private const val PAIR_B_NOTIFY_UUID = "0000000e-0000-1000-8000-00805f9b34fb"

        private fun fullCaps() = DiscoveredCapabilities(
            gattStatus = 0,
            servicesCount = 4,
            hasQingpingService = true,
            hasPairAWrite = true,
            hasPairANotify = true,
            hasPairBWrite = true,
            hasPairBNotify = true,
            hasPairCWrite = false,
            hasPairCNotify = false,
            hasFirmwareRevisionRead = true,
            initialNonCustomReadCount = 1,
            serviceSummaryLines = listOf("Service: 22210000")
        )

        private fun incompleteCaps() = DiscoveredCapabilities(
            gattStatus = 0,
            servicesCount = 0,
            hasQingpingService = false,
            hasPairAWrite = false,
            hasPairANotify = false,
            hasPairBWrite = false,
            hasPairBNotify = false,
            hasPairCWrite = false,
            hasPairCNotify = false,
            hasFirmwareRevisionRead = false,
            initialNonCustomReadCount = 0,
            serviceSummaryLines = emptyList()
        )
    }
}
