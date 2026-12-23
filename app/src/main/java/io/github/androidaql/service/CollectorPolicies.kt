package io.github.androidaql.service

import io.github.androidaql.engine.ExcursionStateMachine

/**
 * Pure, JVM-unit-testable cross-cutting lifecycle, watchdog, companion idle-sleep, and
 * foreground-service-type policies for [AqlCollectorService].
 */
internal object CollectorPolicies {

    fun computeNextWatchdogDelayMs(
        collectorState: ExcursionStateMachine.CollectorState,
        hasBoundUiClients: Boolean,
        isPendingWifiLossDebounce: Boolean,
        hasPendingBlipCleanup: Boolean,
        hasActiveGattOrOta: Boolean,
        isRecentCompanionWake: Boolean,
        isPendingPostUnbindTransition: Boolean
    ): Long {
        if (hasBoundUiClients ||
            isPendingWifiLossDebounce ||
            hasPendingBlipCleanup ||
            hasActiveGattOrOta ||
            isRecentCompanionWake ||
            isPendingPostUnbindTransition
        ) {
            return AqlCollectorService.WATCHDOG_FAST_INTERVAL_MS
        }
        return if (collectorState == ExcursionStateMachine.CollectorState.STATIONARY_KNOWN_AP) {
            AqlCollectorService.WATCHDOG_STATIONARY_BG_INTERVAL_MS
        } else {
            AqlCollectorService.WATCHDOG_ACTIVE_BG_INTERVAL_MS
        }
    }

    fun shouldPersistOngoingExcursionEnd(
        excursionId: Long,
        latestSampleEpochSec: Long,
        lastPersistedExcursionId: Long?,
        lastPersistedEpochSec: Long,
        hasBoundUiClients: Boolean,
        force: Boolean = false
    ): Boolean {
        if (force || lastPersistedExcursionId != excursionId) return true
        if (latestSampleEpochSec <= lastPersistedEpochSec) return false
        val minIntervalSec = if (hasBoundUiClients) {
            AqlCollectorService.ONGOING_EXCURSION_END_PERSIST_FOREGROUND_INTERVAL_SEC
        } else {
            AqlCollectorService.ONGOING_EXCURSION_END_PERSIST_INTERVAL_SEC
        }
        return (latestSampleEpochSec - lastPersistedEpochSec) >= minIntervalSec
    }

    fun shouldRequestLocationForegroundServiceType(
        hasFineLocation: Boolean,
        hasBackgroundLocation: Boolean,
        hasBoundUiClients: Boolean,
        startReason: String,
        alreadyHasLocationForegroundCapability: Boolean
    ): Boolean {
        if (!hasFineLocation) return false
        if (hasBackgroundLocation || hasBoundUiClients || alreadyHasLocationForegroundCapability) return true
        return startReason == "activity" || startReason == "client_bind" || startReason == "permission_change"
    }

    fun shouldShowStopNotificationAction(hasActiveExcursion: Boolean): Boolean = !hasActiveExcursion

    fun shouldAllowCompanionAutoWake(isUserStopped: Boolean): Boolean = !isUserStopped

    fun shouldApplyCompanionWakeBoost(
        wasSleepingForAbsentCompanion: Boolean,
        isBleScanning: Boolean,
        collectorState: ExcursionStateMachine.CollectorState
    ): Boolean =
        wasSleepingForAbsentCompanion ||
            !isBleScanning ||
            collectorState == ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE

    fun shouldResumePersistedDemoStream(
        isDemoDataEnabled: Boolean,
        isDemoStreamPersisted: Boolean,
        isDemoStreamRunning: Boolean,
        isUserStopping: Boolean
    ): Boolean = isDemoDataEnabled &&
        isDemoStreamPersisted &&
        !isDemoStreamRunning &&
        !isUserStopping

    fun shouldSleepForAbsentCompanion(input: AqlCollectorService.CompanionIdleSleepInput): Boolean {
        if (!input.hasLinkedCompanionDevice) return false
        if (input.collectorState != ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE) return false
        if (input.hasActiveExcursion ||
            input.hasPendingBlipCleanup ||
            input.hasBoundUiClients ||
            input.isDemoStreamRunning ||
            input.isOtaUpgradeInFlight ||
            input.hasActiveGattSession ||
            input.isInUnprovisionedGattKeepAliveWindow ||
            input.isManualExcursionOverride
        ) {
            return false
        }
        val idleSince = input.idleOutOfRangeSinceMs ?: return false
        val effectiveStartMs = maxOf(
            idleSince,
            input.lastUiUnbindMs,
            input.serviceStartedAtMs,
            input.lastCompanionAppearedMs
        )
        val requiredGraceMs = when {
            input.lastLiveBleHeardMs <= 0L -> AqlCollectorService.COMPANION_COLD_IDLE_SLEEP_GRACE_MS
            input.companionDisappearedAtMs != null &&
                input.companionDisappearedAtMs >= input.lastLiveBleHeardMs ->
                AqlCollectorService.COMPANION_DISAPPEARED_SLEEP_GRACE_MS
            else -> AqlCollectorService.COMPANION_IDLE_SLEEP_GRACE_MS
        }
        return (input.nowMs - effectiveStartMs) >= requiredGraceMs
    }
}
