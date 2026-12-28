package io.github.androidaql.service

import io.github.androidaql.ble.QingpingBleParser
import io.github.androidaql.engine.ExcursionStateMachine
import java.util.ArrayDeque
import java.util.Locale

/**
 * No-I/O, deterministic state machine for CGDN1 Bluetooth GATT sessions.
 *
 * Uses a sealed [State] ADT so phase-specific data cannot drift out of sync, delegates when-to-connect
 * cooldowns/intervals to [GattReconnectScheduler], and routes all terminal transitions through
 * [terminateSession] using [SessionOutcome].
 */
internal class GattSessionStateMachine(
    private val generateRandomAuthToken: () -> ByteArray = ServicePreferences::generateRandomAuthToken,
    private val scheduler: GattReconnectScheduler = GattReconnectScheduler()
) {

    enum class Phase {
        IDLE,
        PREEMPT_SETTLING,
        CONNECTING,
        DISCOVERING,
        RUNNING_OPS,
        AWAITING_AUTH_CONFIRM,
        AWAITING_REPLY,
        AWAITING_OTA_REPLIES,
        POST_OPS_DISCONNECT_DELAY,
        POST_OTA_COMPLETE_DELAY,
        HELD_OPEN,
        WAITING_RETRY
    }

    enum class TimerKind {
        CONNECT_TIMEOUT,
        DISCOVER_TIMEOUT,
        OP_STEP,
        AUTH_TIMEOUT,
        REPLY_TIMEOUT,
        OTA_WATCHDOG,
        POST_OPS_CLOSE,
        OTA_COMPLETE_CLOSE,
        RECONNECT
    }

    sealed class SessionKind {
        data class Ota(val url: String) : SessionKind()
        data class Wifi(val ssid: String, val password: String) : SessionKind() {
            override fun toString(): String = "Wifi(ssid=$ssid, password=<redacted>)"
        }
        data class OneShotScript(val script: String) : SessionKind()
        object AutoOrKeepAlive : SessionKind()

        val isOta: Boolean get() = this is Ota
        val isWifi: Boolean get() = this is Wifi
        val isOneShotScript: Boolean get() = this is OneShotScript
        val isExplicit: Boolean get() = isOta || isWifi || isOneShotScript
    }

    data class MonitorContext(
        val devConfig: AqlCollectorService.DevKeepAliveConfig,
        val isProvisionedNormalMode: Boolean?,
        val isBtHomeV2: Boolean?,
        val lastSampledFrameTimestampMs: Long?,
        val isSleepingForAbsentCompanion: Boolean
    )

    data class DiscoveredCapabilities(
        val gattStatus: Int,
        val servicesCount: Int,
        val hasQingpingService: Boolean,
        val hasPairAWrite: Boolean,
        val hasPairANotify: Boolean,
        val hasPairBWrite: Boolean,
        val hasPairBNotify: Boolean,
        val hasPairCWrite: Boolean,
        val hasPairCNotify: Boolean,
        val hasFirmwareRevisionRead: Boolean,
        val initialNonCustomReadCount: Int,
        val serviceSummaryLines: List<String>
    )

    sealed class Effect {
        data class ConnectGatt(val sessionId: Int, val mac: String, val cfgEpoch: Int) : Effect()
        data class CloseGatt(val sessionId: Int?, val disconnectFirst: Boolean) : Effect()
        data class DiscoverServices(val sessionId: Int, val mac: String, val cfgEpoch: Int) : Effect()
        object StopBleScan : Effect()
        object StartBleScan : Effect()
        data class ReadInitialNonCustomChar(val sessionId: Int, val index: Int) : Effect()
        data class ReadFirmwareRevision(val sessionId: Int) : Effect()
        data class EnableCccd(val sessionId: Int, val pair: QingpingGattProtocol.CharPair) : Effect()
        data class WriteChar(
            val sessionId: Int,
            val mac: String,
            val op: QingpingGattProtocol.PlannedGattOp.WriteChar
        ) : Effect()
        data class SaveAuthToken(val mac: String, val token: ByteArray) : Effect()
        data class ScheduleTimer(val kind: TimerKind, val sessionId: Int, val delayMs: Long) : Effect()
        data class CancelTimer(val kind: TimerKind) : Effect()
        object CancelAllTimers : Effect()
        data class LogHwEvent(val event: String, val fields: Map<String, Any?>) : Effect()
        data class AppendRawFrameLog(val entry: String) : Effect()
        data class ReplaceDiscoveredServicesLog(val lines: List<String>) : Effect()
        object ClearDiscoveredServicesLog : Effect()
        object NotifyListeners : Effect()
    }

    private sealed class QueuedOp {
        data class ReadInitialNonCustomChar(val index: Int) : QueuedOp()
        object ReadFirmwareRevision : QueuedOp()
        data class EnableCccd(val pair: QingpingGattProtocol.CharPair) : QueuedOp()
        data class WriteChar(val op: QingpingGattProtocol.PlannedGattOp.WriteChar) : QueuedOp()
        object CheckWifiAssocTimeout : QueuedOp()
        data class Wait(val durationMs: Long) : QueuedOp()
    }

    private data class PendingReconnect(
        val token: Int,
        val mac: String,
        val kind: SessionKind,
        val cfgEpoch: Int,
        val disconnectAfterDiscovery: Boolean,
        val connectAttempt: Int,
        val maxConnectAttempts: Int
    )

    private class ActiveSession(
        val sessionId: Int,
        val mac: String,
        val kind: SessionKind,
        val disconnectAfterDiscovery: Boolean,
        val connectAttempt: Int,
        val maxConnectAttempts: Int,
        val sessionStartMs: Long,
        val sessionCfg: AqlCollectorService.DevKeepAliveConfig
    ) {
        val shouldAutoDisconnect: Boolean = disconnectAfterDiscovery && !kind.isOta
        var connectedOk: Boolean = false
        var servicesCount: Int = 0
        var summaryLogged: Boolean = false
        var servicesDiscoveredOk: Boolean = false
        var plannedSetupWriteCount: Int = 0
        var requiresSetupWrites: Boolean = false
        var requiresSetupAck: Boolean = false
        var setupAckReceived: Boolean = false
        var hasFirmwareRevisionRead: Boolean = false
        var otaChunkCount: Int = 0
        var hasWrittenTerminalCommand: Boolean = false
        var wifiTerminalStatusLogged: Boolean = false
        var pendingPairingAuthToken: ByteArray? = null
        var wifiAssocResultReceived: Boolean = false
        val opsQueue: ArrayDeque<QueuedOp> = ArrayDeque()
        val writesSent: MutableList<String> = mutableListOf()
        val notifiesRcvd: MutableList<String> = mutableListOf()
        val readsRcvd: MutableList<String> = mutableListOf()
    }

    private sealed class State {
        object Idle : State()
        data class PreemptSettling(val reconnect: PendingReconnect) : State()
        data class WaitingRetry(val reconnect: PendingReconnect) : State()
        data class Connecting(val session: ActiveSession) : State()
        data class Discovering(val session: ActiveSession) : State()
        data class RunningOps(val session: ActiveSession) : State()
        data class AwaitingReply(
            val session: ActiveSession,
            val expected: QingpingGattProtocol.ExpectedWriteReply
        ) : State()
        data class AwaitingOtaReplies(val session: ActiveSession) : State()
        data class PostOpsCloseDelay(val session: ActiveSession, val setupComplete: Boolean) : State()
        data class PostOtaCompleteDelay(val session: ActiveSession) : State()
        data class HeldOpen(val session: ActiveSession) : State()

        val activeSession: ActiveSession?
            get() = when (this) {
                is Connecting -> session
                is Discovering -> session
                is RunningOps -> session
                is AwaitingReply -> session
                is AwaitingOtaReplies -> session
                is PostOpsCloseDelay -> session
                is PostOtaCompleteDelay -> session
                is HeldOpen -> session
                Idle, is PreemptSettling, is WaitingRetry -> null
            }

        val phase: Phase
            get() = when (this) {
                Idle -> Phase.IDLE
                is PreemptSettling -> Phase.PREEMPT_SETTLING
                is WaitingRetry -> Phase.WAITING_RETRY
                is Connecting -> Phase.CONNECTING
                is Discovering -> Phase.DISCOVERING
                is RunningOps -> Phase.RUNNING_OPS
                is AwaitingReply -> when (expected) {
                    is QingpingGattProtocol.ExpectedWriteReply.PairAAuthConfirm -> Phase.AWAITING_AUTH_CONFIRM
                    is QingpingGattProtocol.ExpectedWriteReply.PairBStatusAck -> Phase.AWAITING_REPLY
                }
                is AwaitingOtaReplies -> Phase.AWAITING_OTA_REPLIES
                is PostOpsCloseDelay -> Phase.POST_OPS_DISCONNECT_DELAY
                is PostOtaCompleteDelay -> Phase.POST_OTA_COMPLETE_DELAY
                is HeldOpen -> Phase.HELD_OPEN
            }
    }

    private sealed class SessionOutcome {
        data class Disconnected(val status: Int, val statusTextOverride: String? = null, val disconnectFirst: Boolean = false) : SessionOutcome()
        data class WifiSetupRejected(val reason: String, val statusText: String, val gattStatus: Int) : SessionOutcome()
        data class SetupError(val error: String, val gattStatus: Int) : SessionOutcome()
        data class AuthRejected(val cmd: Int, val statusCode: Int, val rawHex: String) : SessionOutcome()
        data class AuthTimedOut(val timeoutMs: Long) : SessionOutcome()
        data class OtaRejected(val rawValue: Int, val rawHex: String, val errorDetail: String) : SessionOutcome()
        data class OtaTimedOut(val timeoutMs: Long) : SessionOutcome()
        object PostOpsCompleted : SessionOutcome()
        object OtaCompleted : SessionOutcome()
    }

    private var state: State = State.Idle

    val phase: Phase
        get() = state.phase

    var gattStatusText: String = "Disconnected (Passive Mode)"
        private set

    @Volatile
    var isOtaUpgradeInFlight: Boolean = false
        private set

    @Volatile
    private var pendingOneShotGattScript: String? = null

    @Volatile
    private var pendingWifiCredentials: Pair<String, String>? = null

    @Volatile
    private var pendingOtaUrl: String? = null

    private var gattSessionSeq: Int = 0
    private var reconnectSeq: Int = 0

    fun setStatusText(status: String) {
        gattStatusText = status
    }

    fun queueOtaUpgrade(url: String) {
        pendingOtaUrl = url
        isOtaUpgradeInFlight = true
    }

    fun queueWifiCredentials(ssid: String, password: String) {
        pendingWifiCredentials = ssid to password
    }

    fun queueOneShotGattScript(script: String) {
        pendingOneShotGattScript = script
    }

    fun hasActiveGattSession(): Boolean = isOtaUpgradeInFlight || state !is State.Idle

    fun hasActiveGattOrPendingOps(): Boolean =
        hasActiveGattSession() ||
            pendingOtaUrl != null ||
            pendingWifiCredentials != null ||
            pendingOneShotGattScript != null

    fun needsActiveUnprovisionedGattDiscovery(ctx: MonitorContext): Boolean =
        scheduler.needsActiveUnprovisionedGattDiscovery(ctx)

    fun isInUnprovisionedGattKeepAliveWindow(ctx: MonitorContext, nowMs: Long): Boolean =
        scheduler.isInUnprovisionedGattKeepAliveWindow(ctx, nowMs)

    fun onShutdownZeroFrame() {
        scheduler.onShutdownZeroFrame()
    }

    fun onUnprovisionedModeEntered() {
        scheduler.onUnprovisionedModeEntered()
    }

    fun onMonitorFrameAssembled(timestampMs: Long, deltaMs: Long) {
        scheduler.onMonitorFrameAssembled(timestampMs, deltaMs)
    }

    fun onExcursionStarted(ctx: MonitorContext, nowMs: Long) {
        scheduler.onExcursionStarted(ctx, nowMs)
    }

    fun onSignalGapCheck(collectorState: ExcursionStateMachine.CollectorState, nowMs: Long) {
        scheduler.onSignalGapCheck(collectorState, state.activeSession != null, nowMs)
    }

    fun onNonFdcdQingpingHeard(mac: String, ctx: MonitorContext, nowMs: Long): List<Effect> {
        if (!scheduler.shouldConnectOnNonFdcdHeard(ctx, isOtaUpgradeInFlight, state !is State.Idle, nowMs)) {
            return emptyList()
        }
        scheduler.onSessionAttemptStarted(nowMs)
        return startSession(
            mac = mac,
            kind = consumeNextPendingKind() ?: SessionKind.AutoOrKeepAlive,
            disconnectAfterDiscovery = true,
            connectAttempt = 1,
            maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS,
            ctx = ctx,
            nowMs = nowMs
        )
    }

    fun onFdcdUnprovisionedHeard(
        mac: String?,
        packetTimestampMs: Long,
        ctx: MonitorContext,
        nowMs: Long
    ): List<Effect> {
        if (!scheduler.shouldConnectOnFdcdUnprovisionedHeard(
                mac = mac,
                packetTimestampMs = packetTimestampMs,
                ctx = ctx,
                isOtaUpgradeInFlight = isOtaUpgradeInFlight,
                hasActiveOrPendingSession = state !is State.Idle,
                nowMs = nowMs
            ) || mac == null
        ) {
            return emptyList()
        }
        scheduler.onSessionAttemptStarted(nowMs)
        return startSession(
            mac = mac,
            kind = consumeNextPendingKind() ?: SessionKind.AutoOrKeepAlive,
            disconnectAfterDiscovery = true,
            connectAttempt = 1,
            maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS,
            ctx = ctx,
            nowMs = nowMs
        )
    }

    fun triggerManualGattInspection(targetMac: String?, ctx: MonitorContext, nowMs: Long): List<Effect> {
        if (targetMac == null) {
            return setStatusAndNotify("No CGDN1 BLE device seen yet to connect GATT")
        }
        return startSession(
            mac = targetMac,
            kind = consumeNextPendingKind() ?: SessionKind.AutoOrKeepAlive,
            disconnectAfterDiscovery = false,
            connectAttempt = 1,
            maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS,
            ctx = ctx,
            nowMs = nowMs
        )
    }

    fun triggerImmediateKeepAlivePoke(
        reason: String,
        targetMac: String?,
        ctx: MonitorContext,
        nowMs: Long
    ): List<Effect> {
        val cfg = ctx.devConfig
        val effects = mutableListOf<Effect>()
        if (isOtaUpgradeInFlight && reason != "adb_ota_upgrade") {
            effects.add(
                Effect.LogHwEvent(
                    "DEV_GATT_POKE_SUPPRESSED",
                    mapOf("cfg_epoch" to cfg.configEpoch, "reason" to reason)
                )
            )
            return effects
        }
        if (targetMac == null) {
            if (reason == "adb_ota_upgrade") {
                isOtaUpgradeInFlight = false
                pendingOtaUrl = null
                effects.add(
                    Effect.LogHwEvent(
                        "DEV_OTA_REFUSED",
                        mapOf("cfg_epoch" to cfg.configEpoch, "reason" to "no_ble_device_seen")
                    )
                )
            } else if (reason == "adb_wifi_config") {
                pendingWifiCredentials = null
                effects.add(
                    Effect.LogHwEvent(
                        "DEV_WIFI_CONFIG_STATUS",
                        mapOf(
                            "cfg_epoch" to cfg.configEpoch,
                            "connected" to false,
                            "reason" to "no_ble_device_seen"
                        )
                    )
                )
            }
            effects.addAll(setStatusAndNotify("No CGDN1 BLE device seen yet to poke GATT"))
            return effects
        }
        effects.add(
            Effect.LogHwEvent(
                "DEV_MANUAL_POKE",
                mapOf(
                    "cfg_epoch" to cfg.configEpoch,
                    "strategy" to cfg.strategy.id,
                    "mac" to targetMac,
                    "reason" to reason
                )
            )
        )
        val shouldDisconnect = reason != "adb_ota_upgrade"
        effects.addAll(
            startSession(
                mac = targetMac,
                kind = consumeNextPendingKind() ?: SessionKind.AutoOrKeepAlive,
                disconnectAfterDiscovery = shouldDisconnect,
                connectAttempt = 1,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS,
                ctx = ctx,
                nowMs = nowMs
            )
        )
        return effects
    }

    fun manageGattMode(targetMac: String?, ctx: MonitorContext, nowMs: Long): List<Effect> {
        if (isOtaUpgradeInFlight) return emptyList()
        val cfg = ctx.devConfig
        val isPassiveBroadcastActive = ctx.isBtHomeV2 == true || ctx.isProvisionedNormalMode == true
        if (cfg.strategy == AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE || isPassiveBroadcastActive) {
            val effects = mutableListOf<Effect>()
            if (state is State.HeldOpen) {
                effects.addAll(disconnectGatt(clearOtaFlag = true))
                gattStatusText = when {
                    ctx.isBtHomeV2 == true -> "Passive (BTHome v2 Broadcast Active)"
                    ctx.isProvisionedNormalMode == true -> "Passive (Provisioned 0x88 Broadcast Active)"
                    else -> "Disconnected (Dev Strategy: NONE_PASSIVE)"
                }
            } else if (state is State.Idle &&
                ctx.isProvisionedNormalMode == true &&
                cfg.strategy != AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE
            ) {
                gattStatusText = "Passive (Provisioned 0x88 Broadcast Active)"
            }
            return effects
        }

        if (scheduler.shouldConnectPeriodicKeepAlive(
                targetMac = targetMac,
                ctx = ctx,
                isOtaUpgradeInFlight = isOtaUpgradeInFlight,
                hasActiveOrPendingSession = state !is State.Idle,
                nowMs = nowMs
            ) && targetMac != null
        ) {
            scheduler.onSessionAttemptStarted(nowMs)
            return startSession(
                mac = targetMac,
                kind = consumeNextPendingKind() ?: SessionKind.AutoOrKeepAlive,
                disconnectAfterDiscovery = true,
                connectAttempt = 1,
                maxConnectAttempts = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS,
                ctx = ctx,
                nowMs = nowMs
            )
        }
        return emptyList()
    }

    fun resetSessionState(): List<Effect> {
        pendingOneShotGattScript = null
        pendingWifiCredentials = null
        pendingOtaUrl = null
        val effects = disconnectGatt(clearOtaFlag = true).toMutableList()
        scheduler.reset()
        gattStatusText = "Disconnected (Session Reset)"
        effects.add(Effect.ClearDiscoveredServicesLog)
        return effects
    }

    fun disconnectGatt(clearOtaFlag: Boolean = true): List<Effect> {
        val session = state.activeSession
        state = State.Idle
        if (clearOtaFlag) {
            isOtaUpgradeInFlight = false
        }
        return listOf(
            Effect.CancelAllTimers,
            Effect.CloseGatt(session?.sessionId, disconnectFirst = true)
        )
    }

    fun onConnected(sessionId: Int, mac: String, cfgEpoch: Int, status: Int, nowMs: Long): List<Effect> {
        val effects = mutableListOf<Effect>()
        effects.add(
            Effect.LogHwEvent(
                "GATT_CONNECTION_STATE",
                mapOf(
                    "session_id" to sessionId,
                    "cfg_epoch" to cfgEpoch,
                    "mac" to mac,
                    "status" to status,
                    "new_state" to STATE_CONNECTED
                )
            )
        )
        val session = state.activeSession
        if (session == null || session.sessionId != sessionId) {
            return effects
        }
        session.connectedOk = true
        state = State.Discovering(session)
        gattStatusText = if (session.kind.isOta) {
            "Connected OTA #$sessionId (${session.mac}) — Discovering services..."
        } else {
            "Connected GATT #$sessionId (${session.mac}) — Discovering services..."
        }
        effects.add(Effect.CancelTimer(TimerKind.CONNECT_TIMEOUT))
        effects.add(Effect.ScheduleTimer(TimerKind.DISCOVER_TIMEOUT, sessionId, DISCOVER_TIMEOUT_MS))
        effects.add(Effect.DiscoverServices(sessionId, session.mac, session.sessionCfg.configEpoch))
        effects.add(Effect.NotifyListeners)
        return effects
    }

    fun onDisconnected(
        sessionId: Int,
        mac: String,
        cfgEpoch: Int,
        status: Int,
        isSleepingForAbsentCompanion: Boolean,
        nowMs: Long
    ): List<Effect> {
        val effects = mutableListOf<Effect>()
        effects.add(
            Effect.LogHwEvent(
                "GATT_CONNECTION_STATE",
                mapOf(
                    "session_id" to sessionId,
                    "cfg_epoch" to cfgEpoch,
                    "mac" to mac,
                    "status" to status,
                    "new_state" to STATE_DISCONNECTED
                )
            )
        )
        val session = state.activeSession
        if (session == null || session.sessionId != sessionId) {
            return effects
        }
        val awaitingReply = state is State.AwaitingReply
        val hasRemainingNonWaitOps = session.opsQueue.any { it !is QueuedOp.Wait }
        val setupComplete = QingpingGattProtocol.shouldMarkSetupDiscoveryComplete(
            servicesDiscoveredOk = session.servicesDiscoveredOk,
            hasRemainingNonWaitOps = hasRemainingNonWaitOps,
            awaitingAuthConfirmReply = awaitingReply,
            requiresSetupWrites = session.requiresSetupWrites,
            plannedSetupWriteCount = session.plannedSetupWriteCount,
            requiresSetupAck = session.requiresSetupAck,
            setupAckReceived = session.setupAckReceived
        )
        scheduler.onSessionFinished(setupComplete = setupComplete, connectedOk = session.connectedOk, nowMs = nowMs)
        session.pendingPairingAuthToken = null
        session.opsQueue.clear()

        if (QingpingGattProtocol.shouldRetryExplicitSessionDisconnect(
                connectedOk = session.connectedOk,
                isOtaSession = session.kind.isOta,
                isWifiSession = session.kind.isWifi,
                hasPendingOneShotScript = session.kind.isOneShotScript,
                hasWrittenTerminalCommand = session.hasWrittenTerminalCommand,
                connectAttempt = session.connectAttempt,
                maxConnectAttempts = session.maxConnectAttempts
            )
        ) {
            val retryText = if (session.connectedOk) {
                "BLE link dropped before explicit command (status=$status, attempt ${session.connectAttempt}/${session.maxConnectAttempts}); retrying in ${QingpingGattProtocol.EXPLICIT_RETRY_DELAY_MS / 1000.0}s..."
            } else {
                "BLE connect status=$status (attempt ${session.connectAttempt}/${session.maxConnectAttempts}); retrying in ${QingpingGattProtocol.EXPLICIT_RETRY_DELAY_MS / 1000.0}s..."
            }
            effects.addAll(
                scheduleRetry(
                    session = session,
                    summaryStatus = status,
                    disconnectFirst = false,
                    statusText = retryText,
                    nextAttempt = session.connectAttempt + 1,
                    nowMs = nowMs
                )
            )
            return effects
        }

        effects.addAll(
            terminateSession(
                session = session,
                outcome = SessionOutcome.Disconnected(status = status),
                isSleepingForAbsentCompanion = isSleepingForAbsentCompanion,
                nowMs = nowMs
            )
        )
        return effects
    }

    fun onServicesDiscovered(
        sessionId: Int,
        caps: DiscoveredCapabilities,
        savedAuthToken: ByteArray?,
        ctx: MonitorContext,
        nowMs: Long
    ): List<Effect> {
        val current = state as? State.Discovering ?: return emptyList()
        val session = current.session
        if (session.sessionId != sessionId) return emptyList()

        session.servicesCount = caps.servicesCount
        session.hasFirmwareRevisionRead = caps.hasFirmwareRevisionRead
        val effects = mutableListOf<Effect>()
        effects.add(Effect.CancelTimer(TimerKind.DISCOVER_TIMEOUT))

        if (QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                isOtaSession = session.kind.isOta,
                isWifiSession = session.kind.isWifi,
                gattStatus = caps.gattStatus,
                hasQingpingService = caps.hasQingpingService,
                hasPairAWrite = caps.hasPairAWrite,
                hasPairBWrite = caps.hasPairBWrite,
                connectAttempt = session.connectAttempt,
                maxConnectAttempts = session.maxConnectAttempts,
                isOneShotScript = session.kind.isOneShotScript
            )
        ) {
            effects.add(logServicesDiscovered(session, caps))
            val retryText = "GATT #${session.sessionId} incomplete discovery (status=${caps.gattStatus}, services=${caps.servicesCount}, attempt ${session.connectAttempt}/${session.maxConnectAttempts}); retrying in ${QingpingGattProtocol.EXPLICIT_RETRY_DELAY_MS}ms..."
            effects.addAll(
                scheduleRetry(
                    session = session,
                    summaryStatus = caps.gattStatus,
                    disconnectFirst = true,
                    statusText = retryText,
                    nextAttempt = session.connectAttempt + 1,
                    nowMs = nowMs
                )
            )
            return effects
        }

        val plannedOps = mutableListOf<QueuedOp>()
        var localPlannedWriteCount = 0
        var localPendingPairingToken: ByteArray? = null

        fun enqueuePlanned(ops: List<QingpingGattProtocol.PlannedGattOp>) {
            for (op in ops) {
                when (op) {
                    QingpingGattProtocol.PlannedGattOp.ReadFirmwareRevision -> {
                        if (caps.hasFirmwareRevisionRead) {
                            plannedOps.add(QueuedOp.ReadFirmwareRevision)
                        }
                    }
                    is QingpingGattProtocol.PlannedGattOp.EnableCccd -> {
                        if (hasNotifyCharForPair(caps, op.pair)) {
                            plannedOps.add(QueuedOp.EnableCccd(op.pair))
                        }
                    }
                    is QingpingGattProtocol.PlannedGattOp.WriteChar -> {
                        if (hasWriteCharForPair(caps, op.pair)) {
                            localPlannedWriteCount++
                            if ((op.expectedReply as? QingpingGattProtocol.ExpectedWriteReply.PairBStatusAck)?.marksSetupAck == true) {
                                session.requiresSetupAck = true
                            }
                            plannedOps.add(QueuedOp.WriteChar(op))
                        }
                    }
                    QingpingGattProtocol.PlannedGattOp.CheckWifiAssocTimeout -> {
                        plannedOps.add(QueuedOp.CheckWifiAssocTimeout)
                    }
                    is QingpingGattProtocol.PlannedGattOp.Wait -> {
                        plannedOps.add(QueuedOp.Wait(op.durationMs))
                    }
                }
            }
        }

        if (!scheduler.hasCompletedInitialGattDiscovery && !session.kind.isOta && !session.kind.isWifi) {
            for (idx in 0 until caps.initialNonCustomReadCount) {
                plannedOps.add(QueuedOp.ReadInitialNonCustomChar(idx))
            }
        }

        val epochSec = nowMs / 1000L
        try {
            when (val kind = session.kind) {
                is SessionKind.Ota -> {
                    check(caps.hasQingpingService && caps.hasPairBWrite) {
                        "Missing Pair B write characteristic (000D) for OTA"
                    }
                    if (caps.hasPairAWrite && savedAuthToken == null && ctx.isProvisionedNormalMode == true) {
                        error("No saved auth token for configured 0x88 monitor; hold touch-bar ~7s to re-pair")
                    }
                    val hasPairAAuth = caps.hasPairAWrite && savedAuthToken != null
                    val authToken = savedAuthToken ?: ByteArray(ServicePreferences.AUTH_TOKEN_BYTE_LENGTH)
                    val plan = QingpingGattProtocol.planOtaSessionOps(
                        otaUrl = kind.url,
                        authToken = authToken,
                        hasPairAWrite = hasPairAAuth
                    )
                    session.otaChunkCount = plan.chunkCount
                    enqueuePlanned(plan.ops)
                }
                is SessionKind.Wifi -> {
                    check(caps.hasQingpingService && caps.hasPairAWrite && caps.hasPairBWrite) {
                        "Missing Pair A/Pair B characteristics for Wi-Fi configuration"
                    }
                    when (
                        val authPlan = QingpingGattProtocol.resolveWifiSessionAuthPlan(
                            isProvisionedNormalMode = ctx.isProvisionedNormalMode,
                            savedToken = savedAuthToken
                        )
                    ) {
                        is QingpingGattProtocol.WifiSessionAuthPlan.UseSavedToken -> {
                            enqueuePlanned(
                                QingpingGattProtocol.planWifiProvisioningOps(
                                    ssid = kind.ssid,
                                    password = kind.password,
                                    authToken = authPlan.token,
                                    epochSec = epochSec,
                                    bindNewToken = false
                                )
                            )
                        }
                        QingpingGattProtocol.WifiSessionAuthPlan.BindNewToken -> {
                            val authToken = generateRandomAuthToken()
                            localPendingPairingToken = authToken
                            enqueuePlanned(
                                QingpingGattProtocol.planWifiProvisioningOps(
                                    ssid = kind.ssid,
                                    password = kind.password,
                                    authToken = authToken,
                                    epochSec = epochSec,
                                    bindNewToken = true
                                )
                            )
                        }
                        QingpingGattProtocol.WifiSessionAuthPlan.MissingSavedTokenInProvisionedMode -> {
                            effects.addAll(
                                terminateSession(
                                    session = session,
                                    outcome = SessionOutcome.WifiSetupRejected(
                                        reason = "no_saved_token",
                                        statusText = "Wi-Fi config #${session.sessionId} failed: no saved token for 0x88 monitor (hold touch-bar ~7s to re-pair)",
                                        gattStatus = caps.gattStatus
                                    ),
                                    isSleepingForAbsentCompanion = ctx.isSleepingForAbsentCompanion,
                                    nowMs = nowMs,
                                    extraEvents = listOf(logServicesDiscovered(session, caps))
                                )
                            )
                            return effects
                        }
                        QingpingGattProtocol.WifiSessionAuthPlan.UnknownMonitorMode -> {
                            effects.addAll(
                                terminateSession(
                                    session = session,
                                    outcome = SessionOutcome.WifiSetupRejected(
                                        reason = "unknown_mode",
                                        statusText = "Wi-Fi config #${session.sessionId} failed: monitor mode unknown (await telemetry advert and retry)",
                                        gattStatus = caps.gattStatus
                                    ),
                                    isSleepingForAbsentCompanion = ctx.isSleepingForAbsentCompanion,
                                    nowMs = nowMs,
                                    extraEvents = listOf(logServicesDiscovered(session, caps))
                                )
                            )
                            return effects
                        }
                    }
                }
                is SessionKind.OneShotScript -> {
                    check(caps.hasQingpingService) {
                        "Missing Qingping GATT service for developer script"
                    }
                    val rotatesToken = QingpingGattProtocol.scriptIncludesAuthInit(kind.script) && caps.hasPairAWrite
                    val authToken = if (rotatesToken) {
                        generateRandomAuthToken().also { localPendingPairingToken = it }
                    } else {
                        savedAuthToken ?: generateRandomAuthToken().also {
                            effects.add(Effect.SaveAuthToken(session.mac, it))
                        }
                    }
                    enqueuePlanned(
                        QingpingGattProtocol.planOneShotScriptOps(
                            script = kind.script,
                            authToken = authToken,
                            epochSec = epochSec
                        )
                    )
                }
                SessionKind.AutoOrKeepAlive -> {
                    if (caps.hasQingpingService &&
                        session.sessionCfg.strategy == AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP
                    ) {
                        if (ctx.isProvisionedNormalMode != true && caps.hasPairAWrite) {
                            val authToken = generateRandomAuthToken()
                            localPendingPairingToken = authToken
                            enqueuePlanned(
                                QingpingGattProtocol.planAutoOfflineSetupOps(
                                    authToken = authToken,
                                    epochSec = epochSec,
                                    hasPairBWrite = caps.hasPairBWrite
                                )
                            )
                        }
                    } else if (caps.hasQingpingService && caps.hasPairAWrite) {
                        val candidateToken = generateRandomAuthToken()
                        val ops = QingpingGattProtocol.planPeriodicKeepAliveOps(
                            strategy = session.sessionCfg.strategy,
                            authToken = candidateToken,
                            epochSec = epochSec,
                            lastWindowReset1101Ms = scheduler.lastWindowReset1101Ms,
                            nowMs = nowMs
                        )
                        if (ops.any { it is QingpingGattProtocol.PlannedGattOp.WriteChar && it.marksWindowReset1101 }) {
                            localPendingPairingToken = candidateToken
                        }
                        enqueuePlanned(ops)
                    }
                }
            }
        } catch (e: Exception) {
            val errMsg = e.message ?: e.javaClass.simpleName
            effects.addAll(
                terminateSession(
                    session = session,
                    outcome = SessionOutcome.SetupError(errMsg, caps.gattStatus),
                    isSleepingForAbsentCompanion = ctx.isSleepingForAbsentCompanion,
                    nowMs = nowMs,
                    extraEvents = listOf(logServicesDiscovered(session, caps))
                )
            )
            return effects
        }

        effects.add(logServicesDiscovered(session, caps))
        session.servicesDiscoveredOk = caps.gattStatus == GATT_SUCCESS && caps.servicesCount > 0
        session.pendingPairingAuthToken = localPendingPairingToken
        session.plannedSetupWriteCount = localPlannedWriteCount
        session.requiresSetupWrites = session.shouldAutoDisconnect &&
            !session.kind.isExplicit &&
            session.sessionCfg.strategy != AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE
        session.opsQueue.addAll(plannedOps)
        state = State.RunningOps(session)

        if (!ctx.isSleepingForAbsentCompanion) {
            effects.add(Effect.StartBleScan)
        }
        effects.add(Effect.ReplaceDiscoveredServicesLog(caps.serviceSummaryLines))
        gattStatusText = if (session.kind.isOta) {
            "OTA #${session.sessionId}: queuing ${session.opsQueue.size} ops..."
        } else {
            "GATT #${session.sessionId} (${session.sessionCfg.strategy.id}): running ${session.opsQueue.size} ops..."
        }
        effects.add(Effect.NotifyListeners)
        effects.add(Effect.ScheduleTimer(TimerKind.OP_STEP, session.sessionId, INITIAL_OP_STEP_DELAY_MS))
        return effects
    }

    fun onCharRead(sessionId: Int, mac: String, charUuid: String, value: ByteArray, status: Int): List<Effect> {
        val session = state.activeSession
        val hex = QingpingBleParser.toHexString(value)
        val ascii = value.map { b ->
            val c = b.toInt() and 0xFF
            if (c in 32..126) c.toChar() else '.'
        }.joinToString("")
        if (session != null && session.sessionId == sessionId) {
            session.readsRcvd.add("${charUuid.take(8)}:$ascii")
        }
        return listOf(
            Effect.LogHwEvent(
                "GATT_CHAR_READ",
                mapOf(
                    "session_id" to sessionId,
                    "mac" to mac,
                    "char_uuid" to charUuid,
                    "status" to status,
                    "raw_hex" to hex,
                    "ascii" to ascii
                )
            ),
            Effect.AppendRawFrameLog("GATT READ [${charUuid.take(8)}]: $hex ($ascii)"),
            Effect.NotifyListeners
        )
    }

    fun onCharWriteFailed(sessionId: Int): List<Effect> {
        val waiting = state as? State.AwaitingReply ?: return emptyList()
        if (waiting.session.sessionId != sessionId) return emptyList()
        val cancelKind = when (waiting.expected) {
            is QingpingGattProtocol.ExpectedWriteReply.PairAAuthConfirm -> TimerKind.AUTH_TIMEOUT
            is QingpingGattProtocol.ExpectedWriteReply.PairBStatusAck -> TimerKind.REPLY_TIMEOUT
        }
        state = State.RunningOps(waiting.session)
        return listOf(
            Effect.CancelTimer(cancelKind),
            Effect.ScheduleTimer(TimerKind.OP_STEP, sessionId, QingpingGattProtocol.GATT_OP_STEP_DELAY_MS)
        )
    }

    fun onCharNotify(
        sessionId: Int,
        mac: String,
        charUuid: String,
        value: ByteArray,
        isSleepingForAbsentCompanion: Boolean,
        nowMs: Long
    ): List<Effect> {
        val session = state.activeSession
        val hex = QingpingBleParser.toHexString(value)
        val charPrefix = if (charUuid.length >= 8) {
            charUuid.substring(4, 8).lowercase(Locale.US)
        } else {
            charUuid.lowercase(Locale.US)
        }
        if (session != null && session.sessionId == sessionId) {
            session.notifiesRcvd.add("$charPrefix:$hex")
        }
        val effects = mutableListOf<Effect>()
        effects.add(
            Effect.LogHwEvent(
                "GATT_CHAR_NOTIFY",
                mapOf(
                    "session_id" to sessionId,
                    "mac" to mac,
                    "char_uuid" to charUuid,
                    "raw_hex" to hex
                )
            )
        )
        effects.add(Effect.AppendRawFrameLog("GATT NOTIFY [${charUuid.take(8)}]: $hex"))
        if (session == null || session.sessionId != sessionId) {
            effects.add(Effect.NotifyListeners)
            return effects
        }

        val pairAStatus = QingpingGattProtocol.parsePairAStatusNotify(charPrefix, value)
        if (QingpingGattProtocol.shouldCommitPendingPairingToken(
                pairAStatus = pairAStatus,
                hasPendingPairingToken = session.pendingPairingAuthToken != null
            )
        ) {
            val tokenToCommit = session.pendingPairingAuthToken
            session.pendingPairingAuthToken = null
            if (tokenToCommit != null) {
                effects.add(Effect.SaveAuthToken(session.mac, tokenToCommit))
            }
        }

        if (pairAStatus != null && pairAStatus.cmd == 0x02) {
            if (pairAStatus.isOk) {
                val waiting = state as? State.AwaitingReply
                if (waiting != null && waiting.expected is QingpingGattProtocol.ExpectedWriteReply.PairAAuthConfirm) {
                    state = State.RunningOps(session)
                    effects.add(Effect.CancelTimer(TimerKind.AUTH_TIMEOUT))
                    effects.add(
                        Effect.ScheduleTimer(
                            TimerKind.OP_STEP,
                            session.sessionId,
                            QingpingGattProtocol.GATT_OP_STEP_DELAY_MS
                        )
                    )
                }
            } else if (!session.kind.isOneShotScript) {
                session.pendingPairingAuthToken = null
                session.opsQueue.clear()
                effects.addAll(
                    terminateSession(
                        session = session,
                        outcome = SessionOutcome.AuthRejected(
                            cmd = pairAStatus.cmd,
                            statusCode = pairAStatus.statusCode,
                            rawHex = hex
                        ),
                        isSleepingForAbsentCompanion = isSleepingForAbsentCompanion,
                        nowMs = nowMs
                    )
                )
                return effects
            }
        }

        val pairBStatus = QingpingGattProtocol.parsePairBStatusNotify(charPrefix, value)
        if (pairBStatus != null) {
            val waiting = state as? State.AwaitingReply
            val expectedB = waiting?.expected as? QingpingGattProtocol.ExpectedWriteReply.PairBStatusAck
            if (expectedB != null && expectedB.cmd == pairBStatus.cmd) {
                if (pairBStatus.isOk && expectedB.marksSetupAck) {
                    session.setupAckReceived = true
                }
                state = State.RunningOps(session)
                effects.add(Effect.CancelTimer(TimerKind.REPLY_TIMEOUT))
                effects.add(
                    Effect.ScheduleTimer(
                        TimerKind.OP_STEP,
                        session.sessionId,
                        QingpingGattProtocol.GATT_OP_STEP_DELAY_MS
                    )
                )
            } else if (session.requiresSetupAck && pairBStatus.cmd == 0x02 && pairBStatus.isOk) {
                session.setupAckReceived = true
            }
        }

        val wifiAssocConnected = QingpingGattProtocol.parseWifiAssocNotify(charPrefix, value)
        if (wifiAssocConnected != null) {
            session.wifiAssocResultReceived = true
            session.wifiTerminalStatusLogged = true
            effects.add(
                Effect.LogHwEvent(
                    "DEV_WIFI_CONFIG_STATUS",
                    mapOf(
                        "session_id" to session.sessionId,
                        "cfg_epoch" to session.sessionCfg.configEpoch,
                        "connected" to wifiAssocConnected,
                        "raw_hex" to hex
                    )
                )
            )
            gattStatusText = if (wifiAssocConnected) {
                "Wi-Fi config #${session.sessionId}: associated & DHCP OK ($hex)"
            } else {
                "Wi-Fi config #${session.sessionId}: association failed ($hex)"
            }
        }

        val otaStatus = if (session.kind.isOta && charPrefix == "000e") {
            QingpingBleParser.parsePairBOtaNotify(value)
        } else {
            null
        }
        if (otaStatus != null) {
            when (otaStatus.state) {
                "progress" -> {
                    effects.add(buildOtaStatusEvent(session, otaStatus, hex, rejectDetail = null))
                    gattStatusText = "OTA #${session.sessionId} in progress: ${otaStatus.progressPct}%"
                    effects.add(Effect.ScheduleTimer(TimerKind.OTA_WATCHDOG, session.sessionId, OTA_WATCHDOG_TIMEOUT_MS))
                }
                "rejected" -> {
                    val rejectDetail = QingpingBleParser.describePairBOtaRejectCode(otaStatus.rawValue)
                    effects.add(buildOtaStatusEvent(session, otaStatus, hex, rejectDetail = rejectDetail))
                    effects.addAll(
                        terminateSession(
                            session = session,
                            outcome = SessionOutcome.OtaRejected(otaStatus.rawValue, hex, rejectDetail),
                            isSleepingForAbsentCompanion = isSleepingForAbsentCompanion,
                            nowMs = nowMs
                        )
                    )
                    return effects
                }
                "complete" -> {
                    effects.add(buildOtaStatusEvent(session, otaStatus, hex, rejectDetail = null))
                    isOtaUpgradeInFlight = false
                    state = State.PostOtaCompleteDelay(session)
                    gattStatusText = "OTA #${session.sessionId} complete (${otaStatus.progressPct}%); reading FW / awaiting reboot"
                    effects.add(Effect.CancelTimer(TimerKind.OTA_WATCHDOG))
                    if (session.hasFirmwareRevisionRead) {
                        effects.add(Effect.ReadFirmwareRevision(session.sessionId))
                    }
                    effects.add(
                        Effect.ScheduleTimer(TimerKind.OTA_COMPLETE_CLOSE, session.sessionId, OTA_COMPLETE_CLOSE_DELAY_MS)
                    )
                }
                else -> effects.add(buildOtaStatusEvent(session, otaStatus, hex, rejectDetail = null))
            }
        }
        effects.add(Effect.NotifyListeners)
        return effects
    }

    fun onTimerFired(
        kind: TimerKind,
        sessionId: Int,
        ctx: MonitorContext,
        nowMs: Long
    ): List<Effect> {
        if (kind == TimerKind.RECONNECT) {
            val pending = when (val s = state) {
                is State.PreemptSettling -> s.reconnect
                is State.WaitingRetry -> s.reconnect
                else -> return emptyList()
            }
            if (pending.token != sessionId) return emptyList()
            state = State.Idle
            return startSessionInternal(
                mac = pending.mac,
                kind = pending.kind,
                disconnectAfterDiscovery = pending.disconnectAfterDiscovery,
                connectAttempt = pending.connectAttempt,
                maxConnectAttempts = pending.maxConnectAttempts,
                ctx = ctx,
                nowMs = nowMs
            )
        }

        val session = state.activeSession ?: return emptyList()
        if (session.sessionId != sessionId) return emptyList()

        return when (kind) {
            TimerKind.CONNECT_TIMEOUT -> handleConnectOrDiscoverTimeout(session, isDiscoverTimeout = false, ctx.isSleepingForAbsentCompanion, nowMs)
            TimerKind.DISCOVER_TIMEOUT -> handleConnectOrDiscoverTimeout(session, isDiscoverTimeout = true, ctx.isSleepingForAbsentCompanion, nowMs)
            TimerKind.OP_STEP -> handleOpStep(session, nowMs)
            TimerKind.AUTH_TIMEOUT -> handleAuthTimeout(session, ctx.isSleepingForAbsentCompanion, nowMs)
            TimerKind.REPLY_TIMEOUT -> handleReplyTimeout(session, ctx.isSleepingForAbsentCompanion, nowMs)
            TimerKind.OTA_WATCHDOG -> handleOtaWatchdog(session, ctx.isSleepingForAbsentCompanion, nowMs)
            TimerKind.POST_OPS_CLOSE -> handlePostOpsClose(session, ctx.isSleepingForAbsentCompanion, nowMs)
            TimerKind.OTA_COMPLETE_CLOSE -> terminateSession(session, SessionOutcome.OtaCompleted, ctx.isSleepingForAbsentCompanion, nowMs)
            TimerKind.RECONNECT -> emptyList()
        }
    }

    private fun handleConnectOrDiscoverTimeout(
        session: ActiveSession,
        isDiscoverTimeout: Boolean,
        isSleepingForAbsentCompanion: Boolean,
        nowMs: Long
    ): List<Effect> {
        val matchesPhase = if (isDiscoverTimeout) state is State.Discovering else state is State.Connecting
        if (!matchesPhase) return emptyList()
        scheduler.recordAttemptCooldown(nowMs)
        val stepName = if (isDiscoverTimeout) "discover" else "connect"
        val stepLabel = if (isDiscoverTimeout) "service discovery" else "connect"
        val timeoutMs = if (isDiscoverTimeout) DISCOVER_TIMEOUT_MS else CONNECT_TIMEOUT_MS
        val timeoutEvent = buildGattTimeoutEvent(session, stepName, timeoutMs)
        if (QingpingGattProtocol.shouldRetryExplicitSessionDisconnect(
                connectedOk = session.connectedOk,
                isOtaSession = session.kind.isOta,
                isWifiSession = session.kind.isWifi,
                hasPendingOneShotScript = session.kind.isOneShotScript,
                hasWrittenTerminalCommand = session.hasWrittenTerminalCommand,
                connectAttempt = session.connectAttempt,
                maxConnectAttempts = session.maxConnectAttempts
            )
        ) {
            val retryText = "GATT #${session.sessionId} $stepLabel timed out (attempt ${session.connectAttempt}/${session.maxConnectAttempts}); retrying in ${QingpingGattProtocol.EXPLICIT_RETRY_DELAY_MS / 1000.0}s..."
            return listOf(timeoutEvent) + scheduleRetry(
                session = session,
                summaryStatus = GATT_TIMEOUT_STATUS,
                disconnectFirst = true,
                statusText = retryText,
                nextAttempt = session.connectAttempt + 1,
                nowMs = nowMs
            )
        }
        return terminateSession(
            session = session,
            outcome = SessionOutcome.Disconnected(
                status = GATT_TIMEOUT_STATUS,
                statusTextOverride = "GATT #${session.sessionId} $stepLabel timed out",
                disconnectFirst = true
            ),
            isSleepingForAbsentCompanion = isSleepingForAbsentCompanion,
            nowMs = nowMs,
            extraEvents = listOf(timeoutEvent)
        )
    }

    private fun handleOpStep(session: ActiveSession, nowMs: Long): List<Effect> {
        if (state !is State.RunningOps) return emptyList()
        val effects = mutableListOf<Effect>()
        when (val nextOp = session.opsQueue.pollFirst()) {
            is QueuedOp.ReadInitialNonCustomChar -> {
                effects.add(Effect.ReadInitialNonCustomChar(session.sessionId, nextOp.index))
                effects.add(Effect.ScheduleTimer(TimerKind.OP_STEP, session.sessionId, QingpingGattProtocol.GATT_OP_STEP_DELAY_MS))
            }
            QueuedOp.ReadFirmwareRevision -> {
                effects.add(Effect.ReadFirmwareRevision(session.sessionId))
                effects.add(Effect.ScheduleTimer(TimerKind.OP_STEP, session.sessionId, QingpingGattProtocol.GATT_OP_STEP_DELAY_MS))
            }
            is QueuedOp.EnableCccd -> {
                effects.add(Effect.EnableCccd(session.sessionId, nextOp.pair))
                effects.add(Effect.ScheduleTimer(TimerKind.OP_STEP, session.sessionId, QingpingGattProtocol.GATT_OP_STEP_DELAY_MS))
            }
            is QueuedOp.WriteChar -> {
                val op = nextOp.op
                session.writesSent.add(op.summaryLabel)
                if (op.marksTerminalExplicitWrite || session.kind.isOneShotScript) {
                    session.hasWrittenTerminalCommand = true
                }
                if (op.marksWindowReset1101) {
                    scheduler.onWindowReset1101Sent(nowMs)
                }
                val expected = op.expectedReply
                if (expected != null) {
                    state = State.AwaitingReply(session, expected)
                    val timerKind = when (expected) {
                        is QingpingGattProtocol.ExpectedWriteReply.PairAAuthConfirm -> TimerKind.AUTH_TIMEOUT
                        is QingpingGattProtocol.ExpectedWriteReply.PairBStatusAck -> TimerKind.REPLY_TIMEOUT
                    }
                    effects.add(Effect.ScheduleTimer(timerKind, session.sessionId, expected.timeoutMs))
                }
                effects.add(Effect.WriteChar(session.sessionId, session.mac, op))
                if (op.armsOtaWatchdogOnComplete) {
                    val text = "OTA #${session.sessionId} URL sent (${session.otaChunkCount} chunks); awaiting 000E replies (60s timeout for flash erase)..."
                    gattStatusText = text
                    effects.add(Effect.AppendRawFrameLog(text))
                    effects.add(Effect.ScheduleTimer(TimerKind.OTA_WATCHDOG, session.sessionId, OTA_WATCHDOG_TIMEOUT_MS))
                    effects.add(Effect.NotifyListeners)
                }
                if (expected == null) {
                    effects.add(Effect.ScheduleTimer(TimerKind.OP_STEP, session.sessionId, QingpingGattProtocol.GATT_OP_STEP_DELAY_MS))
                }
            }
            QueuedOp.CheckWifiAssocTimeout -> {
                if (session.kind.isWifi && !session.wifiAssocResultReceived) {
                    session.wifiTerminalStatusLogged = true
                    val text = "Wi-Fi config #${session.sessionId}: timed out awaiting association reply"
                    gattStatusText = text
                    effects.add(
                        Effect.LogHwEvent(
                            "DEV_WIFI_CONFIG_STATUS",
                            mapOf(
                                "session_id" to session.sessionId,
                                "cfg_epoch" to session.sessionCfg.configEpoch,
                                "connected" to false,
                                "reason" to "timeout"
                            )
                        )
                    )
                    effects.add(Effect.AppendRawFrameLog(text))
                    effects.add(Effect.NotifyListeners)
                }
                effects.add(Effect.ScheduleTimer(TimerKind.OP_STEP, session.sessionId, QingpingGattProtocol.GATT_OP_STEP_DELAY_MS))
            }
            is QueuedOp.Wait -> {
                effects.add(Effect.ScheduleTimer(TimerKind.OP_STEP, session.sessionId, nextOp.durationMs))
            }
            null -> {
                val setupComplete = QingpingGattProtocol.shouldMarkSetupDiscoveryComplete(
                    servicesDiscoveredOk = session.servicesDiscoveredOk,
                    hasRemainingNonWaitOps = false,
                    awaitingAuthConfirmReply = false,
                    requiresSetupWrites = session.requiresSetupWrites,
                    plannedSetupWriteCount = session.plannedSetupWriteCount,
                    requiresSetupAck = session.requiresSetupAck,
                    setupAckReceived = session.setupAckReceived
                )
                scheduler.onSessionFinished(setupComplete = setupComplete, connectedOk = true, nowMs = nowMs)
                if (session.shouldAutoDisconnect) {
                    state = State.PostOpsCloseDelay(session, setupComplete)
                    effects.add(Effect.ScheduleTimer(TimerKind.POST_OPS_CLOSE, session.sessionId, POST_OPS_CLOSE_DELAY_MS))
                } else if (session.kind.isOta) {
                    state = State.AwaitingOtaReplies(session)
                    effects.add(Effect.NotifyListeners)
                } else {
                    state = State.HeldOpen(session)
                    gattStatusText = "GATT #${session.sessionId} Held Open (${session.sessionCfg.strategy.id})"
                    effects.add(Effect.NotifyListeners)
                }
            }
        }
        return effects
    }

    private fun handleAuthTimeout(
        session: ActiveSession,
        isSleepingForAbsentCompanion: Boolean,
        nowMs: Long
    ): List<Effect> {
        val waiting = state as? State.AwaitingReply ?: return emptyList()
        if (waiting.expected !is QingpingGattProtocol.ExpectedWriteReply.PairAAuthConfirm) return emptyList()
        session.pendingPairingAuthToken = null
        session.opsQueue.clear()
        return terminateSession(
            session = session,
            outcome = SessionOutcome.AuthTimedOut(QingpingGattProtocol.AUTH_CONFIRM_REPLY_TIMEOUT_MS),
            isSleepingForAbsentCompanion = isSleepingForAbsentCompanion,
            nowMs = nowMs
        )
    }

    private fun handleReplyTimeout(
        session: ActiveSession,
        isSleepingForAbsentCompanion: Boolean,
        nowMs: Long
    ): List<Effect> {
        val waiting = state as? State.AwaitingReply ?: return emptyList()
        if (waiting.expected !is QingpingGattProtocol.ExpectedWriteReply.PairBStatusAck) return emptyList()
        session.opsQueue.clear()
        scheduler.recordAttemptCooldown(nowMs)
        return terminateSession(
            session = session,
            outcome = SessionOutcome.Disconnected(
                status = GATT_TIMEOUT_STATUS,
                statusTextOverride = "GATT #${session.sessionId} timed out awaiting Pair B ACK",
                disconnectFirst = true
            ),
            isSleepingForAbsentCompanion = isSleepingForAbsentCompanion,
            nowMs = nowMs,
            extraEvents = listOf(buildGattTimeoutEvent(session, "pair_b_reply", waiting.expected.timeoutMs))
        )
    }

    private fun handleOtaWatchdog(
        session: ActiveSession,
        isSleepingForAbsentCompanion: Boolean,
        nowMs: Long
    ): List<Effect> {
        if (!isOtaUpgradeInFlight) return emptyList()
        return terminateSession(
            session = session,
            outcome = SessionOutcome.OtaTimedOut(OTA_WATCHDOG_TIMEOUT_MS),
            isSleepingForAbsentCompanion = isSleepingForAbsentCompanion,
            nowMs = nowMs
        )
    }

    private fun handlePostOpsClose(
        session: ActiveSession,
        isSleepingForAbsentCompanion: Boolean,
        nowMs: Long
    ): List<Effect> {
        val setupComplete = (state as? State.PostOpsCloseDelay)?.setupComplete == true
        scheduler.onSessionFinished(setupComplete = setupComplete, connectedOk = true, nowMs = nowMs)
        return terminateSession(
            session = session,
            outcome = SessionOutcome.PostOpsCompleted,
            isSleepingForAbsentCompanion = isSleepingForAbsentCompanion,
            nowMs = nowMs
        )
    }

    private fun consumeNextPendingKind(): SessionKind? {
        val otaUrl = pendingOtaUrl
        if (otaUrl != null) {
            pendingOtaUrl = null
            return SessionKind.Ota(otaUrl)
        }
        val wifiCreds = pendingWifiCredentials
        if (wifiCreds != null) {
            pendingWifiCredentials = null
            return SessionKind.Wifi(wifiCreds.first, wifiCreds.second)
        }
        val script = pendingOneShotGattScript
        if (script != null) {
            pendingOneShotGattScript = null
            return SessionKind.OneShotScript(script)
        }
        return null
    }

    private fun startSession(
        mac: String,
        kind: SessionKind,
        disconnectAfterDiscovery: Boolean,
        connectAttempt: Int,
        maxConnectAttempts: Int,
        ctx: MonitorContext,
        nowMs: Long
    ): List<Effect> {
        val supersededEffects = buildSupersededEvents(state)
        val hadActiveGatt = state.activeSession != null
        val effects = mutableListOf<Effect>()
        effects.addAll(supersededEffects)
        effects.addAll(disconnectGatt(clearOtaFlag = !kind.isOta))
        if (kind.isOta) {
            isOtaUpgradeInFlight = true
        }
        if (hadActiveGatt && kind.isExplicit) {
            val token = ++reconnectSeq
            val reconnect = PendingReconnect(
                token = token,
                mac = mac,
                kind = kind,
                cfgEpoch = ctx.devConfig.configEpoch,
                disconnectAfterDiscovery = disconnectAfterDiscovery,
                connectAttempt = connectAttempt,
                maxConnectAttempts = maxConnectAttempts
            )
            state = State.PreemptSettling(reconnect)
            val text = "Closing previous GATT session before explicit command; connecting in ${QingpingGattProtocol.EXPLICIT_PREEMPT_SETTLE_DELAY_MS}ms..."
            gattStatusText = text
            effects.add(Effect.AppendRawFrameLog(text))
            effects.add(Effect.NotifyListeners)
            effects.add(
                Effect.ScheduleTimer(
                    TimerKind.RECONNECT,
                    token,
                    QingpingGattProtocol.EXPLICIT_PREEMPT_SETTLE_DELAY_MS
                )
            )
            return effects
        }
        effects.addAll(
            startSessionInternal(
                mac = mac,
                kind = kind,
                disconnectAfterDiscovery = disconnectAfterDiscovery,
                connectAttempt = connectAttempt,
                maxConnectAttempts = maxConnectAttempts,
                ctx = ctx,
                nowMs = nowMs
            )
        )
        return effects
    }

    private fun buildSupersededEvents(previous: State): List<Effect.LogHwEvent> {
        val sessionId: Int?
        val cfgEpoch: Int
        val kind: SessionKind
        val suppressWifi: Boolean
        val suppressScript: Boolean
        when (previous) {
            is State.PreemptSettling -> {
                sessionId = null
                cfgEpoch = previous.reconnect.cfgEpoch
                kind = previous.reconnect.kind
                suppressWifi = false
                suppressScript = false
            }
            is State.WaitingRetry -> {
                sessionId = null
                cfgEpoch = previous.reconnect.cfgEpoch
                kind = previous.reconnect.kind
                suppressWifi = false
                suppressScript = false
            }
            is State.PostOtaCompleteDelay -> return emptyList()
            else -> {
                val active = previous.activeSession ?: return emptyList()
                sessionId = active.sessionId
                cfgEpoch = active.sessionCfg.configEpoch
                kind = active.kind
                suppressWifi = active.wifiTerminalStatusLogged
                suppressScript = active.hasWrittenTerminalCommand
            }
        }
        if (!kind.isExplicit) return emptyList()
        val fields = LinkedHashMap<String, Any?>()
        if (sessionId != null) {
            fields["session_id"] = sessionId
        }
        fields["cfg_epoch"] = cfgEpoch
        return when (kind) {
            is SessionKind.Wifi -> {
                if (suppressWifi) emptyList() else {
                    fields["connected"] = false
                    fields["reason"] = "superseded"
                    listOf(Effect.LogHwEvent("DEV_WIFI_CONFIG_STATUS", fields))
                }
            }
            is SessionKind.Ota -> {
                fields["state"] = "superseded"
                listOf(Effect.LogHwEvent("DEV_OTA_STATUS", fields))
            }
            is SessionKind.OneShotScript -> {
                if (suppressScript) emptyList() else {
                    fields["is_ota"] = false
                    fields["error"] = "superseded"
                    listOf(Effect.LogHwEvent("DEV_GATT_SCRIPT_ERROR", fields))
                }
            }
            SessionKind.AutoOrKeepAlive -> emptyList()
        }
    }

    private fun startSessionInternal(
        mac: String,
        kind: SessionKind,
        disconnectAfterDiscovery: Boolean,
        connectAttempt: Int,
        maxConnectAttempts: Int,
        ctx: MonitorContext,
        nowMs: Long
    ): List<Effect> {
        val effects = mutableListOf<Effect>()
        effects.add(Effect.StopBleScan)
        if (kind.isOta) {
            isOtaUpgradeInFlight = true
        }
        val sessionId = ++gattSessionSeq
        val session = ActiveSession(
            sessionId = sessionId,
            mac = mac,
            kind = kind,
            disconnectAfterDiscovery = disconnectAfterDiscovery,
            connectAttempt = connectAttempt,
            maxConnectAttempts = maxConnectAttempts,
            sessionStartMs = nowMs,
            sessionCfg = ctx.devConfig
        )
        state = State.Connecting(session)
        scheduler.onSessionAttemptStarted(nowMs)
        gattStatusText = if (kind.isOta) {
            "Connecting OTA #$sessionId to $mac..."
        } else {
            "Connecting GATT #$sessionId (${ctx.devConfig.strategy.id}) to $mac..."
        }
        effects.add(Effect.NotifyListeners)
        effects.add(Effect.ScheduleTimer(TimerKind.CONNECT_TIMEOUT, sessionId, CONNECT_TIMEOUT_MS))
        effects.add(Effect.ConnectGatt(sessionId, mac, ctx.devConfig.configEpoch))
        return effects
    }

    private fun scheduleRetry(
        session: ActiveSession,
        summaryStatus: Int,
        disconnectFirst: Boolean,
        statusText: String,
        nextAttempt: Int,
        nowMs: Long
    ): List<Effect> {
        val effects = mutableListOf<Effect>()
        effects.add(Effect.CancelAllTimers)
        appendSessionSummaryIfNeeded(effects, session, summaryStatus, nowMs)
        val token = ++reconnectSeq
        val reconnect = PendingReconnect(
            token = token,
            mac = session.mac,
            kind = session.kind,
            cfgEpoch = session.sessionCfg.configEpoch,
            disconnectAfterDiscovery = session.disconnectAfterDiscovery,
            connectAttempt = nextAttempt,
            maxConnectAttempts = session.maxConnectAttempts
        )
        state = State.WaitingRetry(reconnect)
        effects.add(Effect.CloseGatt(session.sessionId, disconnectFirst = disconnectFirst))
        gattStatusText = statusText
        effects.add(Effect.AppendRawFrameLog(statusText))
        effects.add(Effect.NotifyListeners)
        effects.add(Effect.ScheduleTimer(TimerKind.RECONNECT, token, QingpingGattProtocol.EXPLICIT_RETRY_DELAY_MS))
        return effects
    }

    private fun terminateSession(
        session: ActiveSession,
        outcome: SessionOutcome,
        isSleepingForAbsentCompanion: Boolean,
        nowMs: Long,
        extraEvents: List<Effect.LogHwEvent> = emptyList()
    ): List<Effect> {
        val effects = mutableListOf<Effect>()
        effects.add(Effect.CancelAllTimers)

        var summaryStatus = 0
        var clearOtaFlag = true
        var disconnectFirst = true
        var resumeScan = !isSleepingForAbsentCompanion
        var appendRawLog = false
        val statusText: String

        when (outcome) {
            is SessionOutcome.Disconnected -> {
                summaryStatus = outcome.status
                clearOtaFlag = session.kind.isOta
                disconnectFirst = outcome.disconnectFirst
                appendRawLog = outcome.statusTextOverride != null
                statusText = outcome.statusTextOverride
                    ?: "GATT #${session.sessionId} Disconnected (status=${outcome.status}, strategy=${session.sessionCfg.strategy.id})"
                if (session.kind.isOta && isOtaUpgradeInFlight) {
                    effects.add(
                        Effect.LogHwEvent(
                            "DEV_OTA_STATUS",
                            mapOf(
                                "session_id" to session.sessionId,
                                "cfg_epoch" to session.sessionCfg.configEpoch,
                                "state" to "disconnected",
                                "status" to outcome.status
                            )
                        )
                    )
                }
                if (session.kind.isWifi && !session.wifiTerminalStatusLogged) {
                    session.wifiTerminalStatusLogged = true
                    effects.add(
                        Effect.LogHwEvent(
                            "DEV_WIFI_CONFIG_STATUS",
                            mapOf(
                                "session_id" to session.sessionId,
                                "cfg_epoch" to session.sessionCfg.configEpoch,
                                "connected" to false,
                                "reason" to "disconnected",
                                "status" to outcome.status
                            )
                        )
                    )
                }
                if (session.kind.isOneShotScript && !session.hasWrittenTerminalCommand) {
                    effects.add(
                        Effect.LogHwEvent(
                            "DEV_GATT_SCRIPT_ERROR",
                            mapOf(
                                "session_id" to session.sessionId,
                                "cfg_epoch" to session.sessionCfg.configEpoch,
                                "is_ota" to false,
                                "error" to "disconnected (status=${outcome.status})"
                            )
                        )
                    )
                }
            }
            is SessionOutcome.WifiSetupRejected -> {
                summaryStatus = outcome.gattStatus
                appendRawLog = true
                statusText = outcome.statusText
                session.wifiTerminalStatusLogged = true
                effects.add(
                    Effect.LogHwEvent(
                        "DEV_WIFI_CONFIG_STATUS",
                        mapOf(
                            "session_id" to session.sessionId,
                            "cfg_epoch" to session.sessionCfg.configEpoch,
                            "connected" to false,
                            "reason" to outcome.reason
                        )
                    )
                )
            }
            is SessionOutcome.SetupError -> {
                summaryStatus = outcome.gattStatus
                appendRawLog = true
                statusText = "GATT #${session.sessionId} setup error: ${outcome.error}"
                effects.add(
                    Effect.LogHwEvent(
                        "DEV_GATT_SCRIPT_ERROR",
                        mapOf(
                            "session_id" to session.sessionId,
                            "cfg_epoch" to session.sessionCfg.configEpoch,
                            "is_ota" to session.kind.isOta,
                            "error" to outcome.error
                        )
                    )
                )
                if (session.kind.isOta) {
                    effects.add(
                        Effect.LogHwEvent(
                            "DEV_OTA_STATUS",
                            mapOf(
                                "session_id" to session.sessionId,
                                "cfg_epoch" to session.sessionCfg.configEpoch,
                                "state" to "error",
                                "error" to outcome.error
                            )
                        )
                    )
                }
                if (session.kind.isWifi) {
                    session.wifiTerminalStatusLogged = true
                    effects.add(
                        Effect.LogHwEvent(
                            "DEV_WIFI_CONFIG_STATUS",
                            mapOf(
                                "session_id" to session.sessionId,
                                "cfg_epoch" to session.sessionCfg.configEpoch,
                                "connected" to false,
                                "reason" to "setup_error",
                                "error" to outcome.error
                            )
                        )
                    )
                }
            }
            is SessionOutcome.AuthRejected -> {
                appendRawLog = true
                statusText = "GATT #${session.sessionId} auth rejected (${outcome.rawHex})"
                effects.add(
                    Effect.LogHwEvent(
                        "GATT_AUTH_REJECTED",
                        mapOf(
                            "session_id" to session.sessionId,
                            "cfg_epoch" to session.sessionCfg.configEpoch,
                            "mac" to session.mac,
                            "cmd" to outcome.cmd,
                            "status_code" to outcome.statusCode,
                            "raw_hex" to outcome.rawHex
                        )
                    )
                )
                if (session.kind.isOta) {
                    effects.add(
                        Effect.LogHwEvent(
                            "DEV_OTA_STATUS",
                            mapOf(
                                "session_id" to session.sessionId,
                                "cfg_epoch" to session.sessionCfg.configEpoch,
                                "state" to "rejected",
                                "raw_val" to outcome.statusCode,
                                "raw_hex" to outcome.rawHex,
                                "error_detail" to QingpingBleParser.describePairBOtaRejectCode(outcome.statusCode)
                            )
                        )
                    )
                }
                if (session.kind.isWifi) {
                    session.wifiTerminalStatusLogged = true
                    effects.add(
                        Effect.LogHwEvent(
                            "DEV_WIFI_CONFIG_STATUS",
                            mapOf(
                                "session_id" to session.sessionId,
                                "cfg_epoch" to session.sessionCfg.configEpoch,
                                "connected" to false,
                                "reason" to "auth_rejected",
                                "raw_hex" to outcome.rawHex
                            )
                        )
                    )
                }
            }
            is SessionOutcome.AuthTimedOut -> {
                appendRawLog = true
                statusText = "GATT #${session.sessionId} auth reply timed out after ${outcome.timeoutMs / 1000L}s"
                effects.add(
                    Effect.LogHwEvent(
                        "GATT_AUTH_TIMEOUT",
                        mapOf(
                            "session_id" to session.sessionId,
                            "cfg_epoch" to session.sessionCfg.configEpoch,
                            "mac" to session.mac,
                            "timeout_ms" to outcome.timeoutMs
                        )
                    )
                )
                if (session.kind.isOta) {
                    effects.add(
                        Effect.LogHwEvent(
                            "DEV_OTA_STATUS",
                            mapOf(
                                "session_id" to session.sessionId,
                                "cfg_epoch" to session.sessionCfg.configEpoch,
                                "state" to "timeout",
                                "timeout_ms" to outcome.timeoutMs
                            )
                        )
                    )
                }
                if (session.kind.isWifi) {
                    session.wifiTerminalStatusLogged = true
                    effects.add(
                        Effect.LogHwEvent(
                            "DEV_WIFI_CONFIG_STATUS",
                            mapOf(
                                "session_id" to session.sessionId,
                                "cfg_epoch" to session.sessionCfg.configEpoch,
                                "connected" to false,
                                "reason" to "auth_timeout"
                            )
                        )
                    )
                }
            }
            is SessionOutcome.OtaRejected -> {
                statusText = "OTA #${session.sessionId} rejected: ${outcome.errorDetail}"
            }
            is SessionOutcome.OtaTimedOut -> {
                appendRawLog = true
                statusText = "OTA #${session.sessionId} timed out after ${outcome.timeoutMs / 1000L}s without 000E reply"
                effects.add(
                    Effect.LogHwEvent(
                        "DEV_OTA_STATUS",
                        mapOf(
                            "session_id" to session.sessionId,
                            "cfg_epoch" to session.sessionCfg.configEpoch,
                            "state" to "timeout",
                            "timeout_ms" to outcome.timeoutMs
                        )
                    )
                )
            }
            SessionOutcome.PostOpsCompleted -> {
                statusText = "GATT #${session.sessionId} Keep-Alive Complete (${session.sessionCfg.strategy.id})"
            }
            SessionOutcome.OtaCompleted -> {
                resumeScan = false
                statusText = gattStatusText
            }
        }

        effects.addAll(extraEvents)
        if (clearOtaFlag) {
            isOtaUpgradeInFlight = false
        }
        if (appendRawLog) {
            effects.add(Effect.AppendRawFrameLog(statusText))
        }
        appendSessionSummaryIfNeeded(effects, session, summaryStatus, nowMs)
        state = State.Idle
        gattStatusText = statusText
        effects.add(Effect.CloseGatt(session.sessionId, disconnectFirst = disconnectFirst))
        if (resumeScan) {
            effects.add(Effect.StartBleScan)
        }
        effects.add(Effect.NotifyListeners)
        return effects
    }

    private fun buildOtaStatusEvent(
        session: ActiveSession,
        otaStatus: QingpingBleParser.PairBOtaNotifyStatus,
        rawHex: String,
        rejectDetail: String?
    ): Effect.LogHwEvent {
        val statusFields = LinkedHashMap<String, Any?>()
        statusFields["session_id"] = session.sessionId
        statusFields["cfg_epoch"] = session.sessionCfg.configEpoch
        statusFields["state"] = otaStatus.state
        statusFields["raw_val"] = otaStatus.rawValue
        statusFields["progress_pct"] = otaStatus.progressPct
        statusFields["raw_hex"] = rawHex
        if (rejectDetail != null) {
            statusFields["error_detail"] = rejectDetail
        }
        return Effect.LogHwEvent("DEV_OTA_STATUS", statusFields)
    }

    private fun appendSessionSummaryIfNeeded(
        effects: MutableList<Effect>,
        session: ActiveSession,
        disconnectStatus: Int,
        nowMs: Long
    ) {
        if (session.summaryLogged) return
        session.summaryLogged = true
        effects.add(
            Effect.LogHwEvent(
                "GATT_SESSION_SUMMARY",
                mapOf(
                    "session_id" to session.sessionId,
                    "cfg_epoch" to session.sessionCfg.configEpoch,
                    "strategy" to session.sessionCfg.strategy.id,
                    "is_ota" to session.kind.isOta,
                    "mac" to session.mac,
                    "duration_ms" to (nowMs - session.sessionStartMs),
                    "connected_ok" to session.connectedOk,
                    "services_cnt" to session.servicesCount,
                    "disconnect_status" to disconnectStatus,
                    "writes" to session.writesSent.joinToString(","),
                    "notifies" to session.notifiesRcvd.joinToString(","),
                    "reads_cnt" to session.readsRcvd.size
                )
            )
        )
    }

    private fun buildGattTimeoutEvent(
        session: ActiveSession,
        step: String,
        timeoutMs: Long
    ): Effect.LogHwEvent = Effect.LogHwEvent(
        "GATT_TIMEOUT",
        mapOf(
            "session_id" to session.sessionId,
            "cfg_epoch" to session.sessionCfg.configEpoch,
            "mac" to session.mac,
            "step" to step,
            "timeout_ms" to timeoutMs
        )
    )

    private fun logServicesDiscovered(session: ActiveSession, caps: DiscoveredCapabilities): Effect.LogHwEvent =
        Effect.LogHwEvent(
            "GATT_SERVICES_DISCOVERED",
            mapOf(
                "session_id" to session.sessionId,
                "cfg_epoch" to session.sessionCfg.configEpoch,
                "mac" to session.mac,
                "status" to caps.gattStatus,
                "services_count" to caps.servicesCount
            )
        )

    private fun setStatusAndNotify(text: String): List<Effect> {
        gattStatusText = text
        return listOf(Effect.NotifyListeners)
    }

    private fun hasWriteCharForPair(caps: DiscoveredCapabilities, pair: QingpingGattProtocol.CharPair): Boolean =
        when (pair) {
            QingpingGattProtocol.CharPair.PAIR_A -> caps.hasPairAWrite
            QingpingGattProtocol.CharPair.PAIR_B -> caps.hasPairBWrite
            QingpingGattProtocol.CharPair.PAIR_C -> caps.hasPairCWrite
        }

    private fun hasNotifyCharForPair(caps: DiscoveredCapabilities, pair: QingpingGattProtocol.CharPair): Boolean =
        when (pair) {
            QingpingGattProtocol.CharPair.PAIR_A -> caps.hasPairANotify
            QingpingGattProtocol.CharPair.PAIR_B -> caps.hasPairBNotify
            QingpingGattProtocol.CharPair.PAIR_C -> caps.hasPairCNotify
        }

    companion object {
        const val GATT_SUCCESS = 0
        const val STATE_DISCONNECTED = 0
        const val STATE_CONNECTED = 2
        const val INITIAL_OP_STEP_DELAY_MS = 150L
        const val POST_OPS_CLOSE_DELAY_MS = 800L
        const val OTA_COMPLETE_CLOSE_DELAY_MS = 2_000L
        const val OTA_WATCHDOG_TIMEOUT_MS = 60_000L
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val DISCOVER_TIMEOUT_MS = 15_000L
        const val GATT_TIMEOUT_STATUS = 147
    }
}
