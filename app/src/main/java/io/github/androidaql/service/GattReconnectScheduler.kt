package io.github.androidaql.service

import io.github.androidaql.engine.ExcursionStateMachine

/**
 * No-I/O, deterministic scheduler owning when-to-connect cooldowns, intervals, and setup-latch
 * state for CGDN1 GATT sessions. Zero Android framework dependencies.
 */
internal class GattReconnectScheduler {

    var hasCompletedInitialGattDiscovery: Boolean = false
        private set

    var lastPeriodicGattPokeMs: Long = 0L
        private set

    var lastAutoGattAttemptMs: Long = 0L
        private set

    var lastWindowReset1101Ms: Long = 0L
        private set

    var lastMonitorHeardMs: Long = 0L
        private set

    fun needsActiveUnprovisionedGattDiscovery(ctx: GattSessionStateMachine.MonitorContext): Boolean {
        if (ctx.lastSampledFrameTimestampMs == null) return false
        return ctx.devConfig.strategy != AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE &&
            ctx.isProvisionedNormalMode != true &&
            ctx.isBtHomeV2 != true &&
            !hasCompletedInitialGattDiscovery
    }

    fun isInUnprovisionedGattKeepAliveWindow(
        ctx: GattSessionStateMachine.MonitorContext,
        nowMs: Long
    ): Boolean {
        val frameTs = ctx.lastSampledFrameTimestampMs ?: return false
        val lastHeardMs = maxOf(frameTs, lastMonitorHeardMs)
        return QingpingGattProtocol.isWithinUnprovisionedKeepAliveWindow(
            strategy = ctx.devConfig.strategy,
            isProvisionedNormalMode = ctx.isProvisionedNormalMode,
            isBtHomeV2 = ctx.isBtHomeV2,
            lastHeardMs = lastHeardMs,
            nowMs = nowMs
        )
    }

    fun onShutdownZeroFrame() {
        hasCompletedInitialGattDiscovery = false
        lastMonitorHeardMs = 0L
    }

    fun onUnprovisionedModeEntered() {
        hasCompletedInitialGattDiscovery = false
    }

    fun onMonitorFrameAssembled(timestampMs: Long, deltaMs: Long) {
        lastMonitorHeardMs = timestampMs
        if (lastWindowReset1101Ms == 0L || deltaMs >= 60_000L) {
            lastWindowReset1101Ms = timestampMs
        }
    }

    fun onExcursionStarted(ctx: GattSessionStateMachine.MonitorContext, nowMs: Long) {
        if (QingpingGattProtocol.shouldArm24mWindowResetOnExcursionStart(
                strategy = ctx.devConfig.strategy,
                isProvisionedNormalMode = ctx.isProvisionedNormalMode,
                lastWindowReset1101Ms = lastWindowReset1101Ms,
                nowMs = nowMs
            )
        ) {
            lastWindowReset1101Ms = nowMs - 24L * 60_000L
            lastPeriodicGattPokeMs = 0L
        }
    }

    fun onSignalGapCheck(
        collectorState: ExcursionStateMachine.CollectorState,
        hasActiveSession: Boolean,
        nowMs: Long
    ) {
        if ((collectorState == ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE ||
                collectorState == ExcursionStateMachine.CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED) &&
            !hasActiveSession &&
            (nowMs - lastPeriodicGattPokeMs) > 90_000L
        ) {
            hasCompletedInitialGattDiscovery = false
        }
    }

    fun onWindowReset1101Sent(nowMs: Long) {
        lastWindowReset1101Ms = nowMs
    }

    fun onSessionAttemptStarted(nowMs: Long) {
        lastAutoGattAttemptMs = nowMs
    }

    fun onSessionFinished(setupComplete: Boolean, connectedOk: Boolean, nowMs: Long) {
        if (setupComplete) {
            hasCompletedInitialGattDiscovery = true
            lastPeriodicGattPokeMs = nowMs
        } else if (connectedOk) {
            lastAutoGattAttemptMs = nowMs
        }
    }

    fun recordPostOpsFinish(setupComplete: Boolean, nowMs: Long) {
        if (setupComplete) {
            lastPeriodicGattPokeMs = nowMs
        } else {
            lastAutoGattAttemptMs = nowMs
        }
    }

    fun recordAttemptCooldown(nowMs: Long) {
        lastAutoGattAttemptMs = nowMs
    }

    fun shouldConnectOnNonFdcdHeard(
        ctx: GattSessionStateMachine.MonitorContext,
        isOtaUpgradeInFlight: Boolean,
        hasActiveOrPendingSession: Boolean,
        nowMs: Long
    ): Boolean {
        lastMonitorHeardMs = nowMs
        val cfg = ctx.devConfig
        val intervalMs = cfg.intervalSec * 1000L
        val retryMs = cfg.retryCooldownSec * 1000L
        val periodicDue = hasCompletedInitialGattDiscovery &&
            cfg.triggerOnFe95Adv &&
            (nowMs - lastPeriodicGattPokeMs) >= intervalMs
        return !isOtaUpgradeInFlight &&
            cfg.strategy != AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE &&
            ctx.isProvisionedNormalMode != true &&
            (!hasCompletedInitialGattDiscovery || periodicDue) &&
            !hasActiveOrPendingSession &&
            (nowMs - lastAutoGattAttemptMs) >= retryMs
    }

    fun shouldConnectOnFdcdUnprovisionedHeard(
        mac: String?,
        packetTimestampMs: Long,
        ctx: GattSessionStateMachine.MonitorContext,
        isOtaUpgradeInFlight: Boolean,
        hasActiveOrPendingSession: Boolean,
        nowMs: Long
    ): Boolean {
        lastMonitorHeardMs = packetTimestampMs
        val cfg = ctx.devConfig
        val retryMs = cfg.retryCooldownSec * 1000L
        return !isOtaUpgradeInFlight &&
            cfg.strategy != AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE &&
            !hasCompletedInitialGattDiscovery &&
            !hasActiveOrPendingSession &&
            mac != null &&
            (nowMs - lastAutoGattAttemptMs) >= retryMs
    }

    fun shouldConnectPeriodicKeepAlive(
        targetMac: String?,
        ctx: GattSessionStateMachine.MonitorContext,
        isOtaUpgradeInFlight: Boolean,
        hasActiveOrPendingSession: Boolean,
        nowMs: Long
    ): Boolean {
        val lastHeardMs = maxOf(ctx.lastSampledFrameTimestampMs ?: 0L, lastMonitorHeardMs)
        val cfg = ctx.devConfig
        val isPassiveBroadcastActive = ctx.isBtHomeV2 == true || ctx.isProvisionedNormalMode == true
        return QingpingGattProtocol.shouldInitiatePeriodicGattKeepAlive(
            isOtaInFlight = isOtaUpgradeInFlight,
            strategy = cfg.strategy,
            isPassiveBroadcastActive = isPassiveBroadcastActive,
            hasDevice = targetMac != null,
            hasActiveGatt = hasActiveOrPendingSession,
            lastHeardMs = lastHeardMs,
            lastPeriodicPokeMs = lastPeriodicGattPokeMs,
            lastAutoAttemptMs = lastAutoGattAttemptMs,
            intervalMs = cfg.intervalSec * 1000L,
            retryMs = cfg.retryCooldownSec * 1000L,
            nowMs = nowMs
        ) && targetMac != null
    }

    fun reset() {
        hasCompletedInitialGattDiscovery = false
        lastPeriodicGattPokeMs = 0L
        lastAutoGattAttemptMs = 0L
        lastWindowReset1101Ms = 0L
        lastMonitorHeardMs = 0L
    }
}
