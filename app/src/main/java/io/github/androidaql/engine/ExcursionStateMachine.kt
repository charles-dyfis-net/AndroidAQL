package io.github.androidaql.engine

import io.github.androidaql.storage.BleCollectionMode
import kotlin.math.max

/**
 * Pure, deterministic state machine governing:
 * - BLE-gated GPS activation (`Idle_OutOfRange` vs `Stationary_KnownAP` vs `Field_Excursion_Active` vs `Field_Excursion_SignalPaused`)
 * - Decoupled BLE timeouts (`gpsPauseTimeoutSec = 90s` vs `excursionCloseTimeoutSec = 2700s / 45m`)
 * - Context-dependent BLE Collection Mode (forcing `PASSIVE_ONLY` at Saved Wi-Fi Places while
 *   honoring the user's configured Excursion mode during portable trips).
 */
class ExcursionStateMachine(
    val gpsPauseTimeoutSec: Long = 90L,
    val excursionCloseTimeoutSec: Long = 45L * 60L,
    wifiLossDebounceSec: Long = DEFAULT_WIFI_LOSS_DEBOUNCE_SEC
) {
    enum class CollectorState {
        IDLE_OUT_OF_RANGE,
        STATIONARY_KNOWN_AP,
        FIELD_EXCURSION_ACTIVE,
        FIELD_EXCURSION_SIGNAL_PAUSED
    }

    enum class WifiIdentityAccessState {
        AVAILABLE,
        TRANSIENT_UNKNOWN,
        RESTRICTED_BY_OS
    }

    data class TransitionOutput(
        val previousState: CollectorState,
        val currentState: CollectorState,
        val shouldRunGps: Boolean,
        val effectiveBleMode: BleCollectionMode,
        val activeKnownPlaceId: Int,
        val startedNewExcursion: Boolean,
        val closedExcursion: Boolean,
        val startedExcursionStartEpochSec: Long? = null,
        val startedByManualOverride: Boolean = false,
        val closedExcursionEndEpochSec: Long? = null,
        val suggestManualTripEndPlaceId: Int? = null,
        val clearManualTripEndSuggestion: Boolean = false,
        val closedAutoTripDueToRestrictedWifi: Boolean = false
    )

    var wifiLossDebounceSec: Long = wifiLossDebounceSec.coerceAtLeast(0L)
        set(value) { field = value.coerceAtLeast(0L) }

    var currentState: CollectorState = CollectorState.IDLE_OUT_OF_RANGE
        private set

    var lastBlePacketEpochSec: Long = -1L
        private set

    var currentKnownPlaceId: Int = 0
        private set

    var hasConfiguredKnownPlaces: Boolean = true
        private set

    var wifiIdentityAccessState: WifiIdentityAccessState = WifiIdentityAccessState.AVAILABLE
        private set

    var isManualExcursionOverride: Boolean = false
        private set

    private var wifiLostSinceEpochSec: Long? = null
    val isPendingWifiLossDebounce: Boolean
        get() = wifiLostSinceEpochSec != null && currentState == CollectorState.STATIONARY_KNOWN_AP

    private var manualEndHoldUntilKnownPlaceOrBleTimeout: Boolean = false

    var userExcursionBleMode: BleCollectionMode = BleCollectionMode.PERIODIC_GATT_KEEPALIVE

    @Synchronized
    fun reset() {
        currentState = CollectorState.IDLE_OUT_OF_RANGE
        lastBlePacketEpochSec = -1L
        currentKnownPlaceId = 0
        wifiIdentityAccessState = WifiIdentityAccessState.AVAILABLE
        isManualExcursionOverride = false
        wifiLostSinceEpochSec = null
        manualEndHoldUntilKnownPlaceOrBleTimeout = false
    }

    @Synchronized
    fun onBleAdvertisement(
        timestampEpochSec: Long,
        connectedKnownPlaceId: Int,
        hasConfiguredKnownPlaces: Boolean = this.hasConfiguredKnownPlaces,
        wifiIdentityAccessState: WifiIdentityAccessState = this.wifiIdentityAccessState
    ): TransitionOutput {
        lastBlePacketEpochSec = max(lastBlePacketEpochSec, timestampEpochSec)
        val prevKnownPlaceId = currentKnownPlaceId
        currentKnownPlaceId = connectedKnownPlaceId
        this.hasConfiguredKnownPlaces = hasConfiguredKnownPlaces
        this.wifiIdentityAccessState = wifiIdentityAccessState
        return evaluate(timestampEpochSec, previousKnownPlaceId = prevKnownPlaceId)
    }

    @Synchronized
    fun onWifiContextChanged(
        timestampEpochSec: Long,
        connectedKnownPlaceId: Int,
        hasConfiguredKnownPlaces: Boolean = this.hasConfiguredKnownPlaces,
        wifiIdentityAccessState: WifiIdentityAccessState = this.wifiIdentityAccessState
    ): TransitionOutput {
        val prevKnownPlaceId = currentKnownPlaceId
        currentKnownPlaceId = connectedKnownPlaceId
        this.hasConfiguredKnownPlaces = hasConfiguredKnownPlaces
        this.wifiIdentityAccessState = wifiIdentityAccessState
        return evaluate(timestampEpochSec, previousKnownPlaceId = prevKnownPlaceId)
    }

    @Synchronized
    fun onManualTripStart(timestampEpochSec: Long): TransitionOutput {
        isManualExcursionOverride = true
        manualEndHoldUntilKnownPlaceOrBleTimeout = false
        wifiLostSinceEpochSec = null
        if (lastBlePacketEpochSec < 0L || (timestampEpochSec - lastBlePacketEpochSec) > excursionCloseTimeoutSec) {
            lastBlePacketEpochSec = timestampEpochSec - gpsPauseTimeoutSec - 1L
        }
        return evaluate(timestampEpochSec)
    }

    @Synchronized
    fun onManualTripEnd(timestampEpochSec: Long): TransitionOutput {
        isManualExcursionOverride = false
        if (currentKnownPlaceId == 0) {
            manualEndHoldUntilKnownPlaceOrBleTimeout = true
        }
        return evaluate(timestampEpochSec, forceClose = true)
    }

    @Synchronized
    fun currentEffectiveBleMode(): BleCollectionMode = effectiveBleModeForState(currentState, userExcursionBleMode)

    private fun effectiveBleModeForState(
        state: CollectorState,
        excursionBleMode: BleCollectionMode
    ): BleCollectionMode = when (state) {
        CollectorState.FIELD_EXCURSION_ACTIVE,
        CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED -> excursionBleMode
        CollectorState.STATIONARY_KNOWN_AP -> {
            if (excursionBleMode == BleCollectionMode.PASSIVE_ONLY) {
                BleCollectionMode.PASSIVE_ONLY
            } else {
                BleCollectionMode.PERIODIC_GATT_KEEPALIVE
            }
        }
        CollectorState.IDLE_OUT_OF_RANGE -> BleCollectionMode.PASSIVE_ONLY
    }

    @Synchronized
    fun onTimerTick(
        timestampEpochSec: Long,
        bleFreshnessGraceSec: Long = 0L
    ): TransitionOutput {
        return evaluate(timestampEpochSec, bleFreshnessGraceSec = bleFreshnessGraceSec)
    }

    private fun evaluate(
        nowEpochSec: Long,
        forceClose: Boolean = false,
        previousKnownPlaceId: Int = currentKnownPlaceId,
        bleFreshnessGraceSec: Long = 0L
    ): TransitionOutput {
        val prev = currentState
        val bleAgeSec = if (lastBlePacketEpochSec < 0L) Long.MAX_VALUE else (nowEpochSec - lastBlePacketEpochSec)
        val effectiveBleTimeoutSec = gpsPauseTimeoutSec + bleFreshnessGraceSec.coerceAtLeast(0L)
        val isBleFresh = bleAgeSec <= effectiveBleTimeoutSec
        if (!forceClose && (currentKnownPlaceId > 0 || !isBleFresh)) {
            manualEndHoldUntilKnownPlaceOrBleTimeout = false
        }
        if (prev != CollectorState.STATIONARY_KNOWN_AP) {
            wifiLostSinceEpochSec = null
        }
        val effectiveKnownPlaceId = if (currentKnownPlaceId > 0 && !isManualExcursionOverride) {
            currentKnownPlaceId
        } else {
            0
        }
        val suppressAutoTripStart = !isManualExcursionOverride &&
            (wifiIdentityAccessState != WifiIdentityAccessState.AVAILABLE)
        val closeAutoTripForRedactedWifi = !isManualExcursionOverride &&
            (wifiIdentityAccessState == WifiIdentityAccessState.RESTRICTED_BY_OS)
        val baseStationary = forceClose ||
            (effectiveKnownPlaceId > 0) ||
            (!hasConfiguredKnownPlaces && !isManualExcursionOverride) ||
            manualEndHoldUntilKnownPlaceOrBleTimeout
        val isStationaryForStart = baseStationary || suppressAutoTripStart
        val isStationaryForContinue = baseStationary || closeAutoTripForRedactedWifi

        var startedExcursion = false
        var startedExcursionStartSec: Long? = null
        var startedByManual = false
        var closedExcursion = false

        val next = when (prev) {
            CollectorState.IDLE_OUT_OF_RANGE -> {
                when {
                    !isBleFresh -> {
                        if (isManualExcursionOverride && bleAgeSec <= excursionCloseTimeoutSec && !isStationaryForStart) {
                            startedExcursion = true
                            startedExcursionStartSec = nowEpochSec
                            startedByManual = true
                            CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED
                        } else {
                            CollectorState.IDLE_OUT_OF_RANGE
                        }
                    }
                    isStationaryForStart -> CollectorState.STATIONARY_KNOWN_AP
                    else -> {
                        startedExcursion = true
                        startedExcursionStartSec = nowEpochSec
                        startedByManual = isManualExcursionOverride
                        CollectorState.FIELD_EXCURSION_ACTIVE
                    }
                }
            }
            CollectorState.STATIONARY_KNOWN_AP -> {
                when {
                    !isBleFresh -> {
                        wifiLostSinceEpochSec = null
                        if (isManualExcursionOverride && bleAgeSec <= excursionCloseTimeoutSec && !isStationaryForStart) {
                            startedExcursion = true
                            startedExcursionStartSec = nowEpochSec
                            startedByManual = true
                            CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED
                        } else {
                            CollectorState.IDLE_OUT_OF_RANGE
                        }
                    }
                    isStationaryForStart -> {
                        wifiLostSinceEpochSec = null
                        CollectorState.STATIONARY_KNOWN_AP
                    }
                    else -> {
                        if (isManualExcursionOverride || wifiLossDebounceSec <= 0L) {
                            wifiLostSinceEpochSec = null
                            startedExcursion = true
                            startedExcursionStartSec = nowEpochSec
                            startedByManual = isManualExcursionOverride
                            CollectorState.FIELD_EXCURSION_ACTIVE
                        } else {
                            val lostSince = wifiLostSinceEpochSec ?: nowEpochSec.also { wifiLostSinceEpochSec = it }
                            val hasPostDebounceBle = lastBlePacketEpochSec >= (lostSince + wifiLossDebounceSec)
                            if ((nowEpochSec - lostSince) >= wifiLossDebounceSec && hasPostDebounceBle) {
                                wifiLostSinceEpochSec = null
                                startedExcursion = true
                                startedExcursionStartSec = lostSince
                                startedByManual = false
                                CollectorState.FIELD_EXCURSION_ACTIVE
                            } else {
                                CollectorState.STATIONARY_KNOWN_AP
                            }
                        }
                    }
                }
            }
            CollectorState.FIELD_EXCURSION_ACTIVE -> {
                when {
                    isStationaryForContinue -> {
                        closedExcursion = true
                        if (isBleFresh) CollectorState.STATIONARY_KNOWN_AP else CollectorState.IDLE_OUT_OF_RANGE
                    }
                    isBleFresh -> CollectorState.FIELD_EXCURSION_ACTIVE
                    bleAgeSec <= excursionCloseTimeoutSec -> CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED
                    else -> {
                        closedExcursion = true
                        CollectorState.IDLE_OUT_OF_RANGE
                    }
                }
            }
            CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED -> {
                when {
                    isStationaryForContinue -> {
                        closedExcursion = true
                        if (isBleFresh) CollectorState.STATIONARY_KNOWN_AP else CollectorState.IDLE_OUT_OF_RANGE
                    }
                    isBleFresh -> CollectorState.FIELD_EXCURSION_ACTIVE
                    bleAgeSec <= excursionCloseTimeoutSec -> CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED
                    else -> {
                        closedExcursion = true
                        CollectorState.IDLE_OUT_OF_RANGE
                    }
                }
            }
        }

        val closedExcursionEndSec: Long? = if (closedExcursion) {
            if ((prev == CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED || !isBleFresh) && lastBlePacketEpochSec >= 0L) {
                minOf(nowEpochSec, lastBlePacketEpochSec)
            } else {
                nowEpochSec
            }
        } else {
            null
        }

        val wasManualOverride = isManualExcursionOverride
        if (closedExcursion) {
            isManualExcursionOverride = false
        }
        val closedAutoTripDueToRestrictedWifi = closedExcursion &&
            !forceClose &&
            !wasManualOverride &&
            effectiveKnownPlaceId == 0 &&
            hasConfiguredKnownPlaces &&
            !manualEndHoldUntilKnownPlaceOrBleTimeout &&
            closeAutoTripForRedactedWifi &&
            bleAgeSec <= excursionCloseTimeoutSec

        val isManualTripOngoing = isManualExcursionOverride &&
            !closedExcursion &&
            (next == CollectorState.FIELD_EXCURSION_ACTIVE || next == CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED)
        val enteredSavedPlaceDuringManualTrip = isManualTripOngoing &&
            !startedExcursion &&
            currentKnownPlaceId > 0 &&
            currentKnownPlaceId != previousKnownPlaceId
        val leftSavedPlaceDuringManualTrip = isManualTripOngoing &&
            previousKnownPlaceId > 0 &&
            currentKnownPlaceId == 0

        currentState = next
        val shouldRunGps = (next == CollectorState.FIELD_EXCURSION_ACTIVE)
        val effectiveBleMode = effectiveBleModeForState(next, userExcursionBleMode)

        return TransitionOutput(
            previousState = prev,
            currentState = next,
            shouldRunGps = shouldRunGps,
            effectiveBleMode = effectiveBleMode,
            activeKnownPlaceId = if (next == CollectorState.STATIONARY_KNOWN_AP && effectiveKnownPlaceId > 0) effectiveKnownPlaceId else 0,
            startedNewExcursion = startedExcursion,
            closedExcursion = closedExcursion,
            startedExcursionStartEpochSec = startedExcursionStartSec,
            startedByManualOverride = startedByManual,
            closedExcursionEndEpochSec = closedExcursionEndSec,
            suggestManualTripEndPlaceId = if (enteredSavedPlaceDuringManualTrip) currentKnownPlaceId else null,
            clearManualTripEndSuggestion = closedExcursion || leftSavedPlaceDuringManualTrip,
            closedAutoTripDueToRestrictedWifi = closedAutoTripDueToRestrictedWifi
        )
    }

    companion object {
        const val DEFAULT_WIFI_LOSS_DEBOUNCE_SEC = 30L
    }
}
