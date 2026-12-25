package io.github.androidaql

import android.bluetooth.le.ScanSettings
import android.content.Intent
import io.github.androidaql.ble.BleIdentifierMode
import io.github.androidaql.ble.QingpingBleParser
import io.github.androidaql.engine.ExcursionStateMachine
import io.github.androidaql.engine.ExcursionStateMachine.CollectorState
import io.github.androidaql.service.AqlAutoStartReceiver
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.service.BleScanController
import io.github.androidaql.service.CompanionDeviceHelper
import io.github.androidaql.ui.MainActivity
import io.github.androidaql.ui.MainActivity.Companion.ExitConfirmationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundResumeTest {

    @Test
    fun shouldAttemptAutoStartHandlesBootAndPackageReplaced() {
        assertEquals(
            AqlAutoStartReceiver.REASON_BOOT_COMPLETED,
            AqlAutoStartReceiver.shouldAttemptAutoStart(
                action = Intent.ACTION_BOOT_COMPLETED,
                hasBluetoothScanPermission = true
            )
        )
        assertEquals(
            AqlAutoStartReceiver.REASON_PACKAGE_REPLACED,
            AqlAutoStartReceiver.shouldAttemptAutoStart(
                action = Intent.ACTION_MY_PACKAGE_REPLACED,
                hasBluetoothScanPermission = true
            )
        )
    }

    @Test
    fun shouldAttemptAutoStartRejectsMissingPermissionAndUnknownActions() {
        assertNull(
            AqlAutoStartReceiver.shouldAttemptAutoStart(
                action = Intent.ACTION_BOOT_COMPLETED,
                hasBluetoothScanPermission = false
            )
        )
        assertNull(
            AqlAutoStartReceiver.shouldAttemptAutoStart(
                action = Intent.ACTION_MY_PACKAGE_REPLACED,
                hasBluetoothScanPermission = false
            )
        )
        assertNull(
            AqlAutoStartReceiver.shouldAttemptAutoStart(
                action = Intent.ACTION_POWER_CONNECTED,
                hasBluetoothScanPermission = true
            )
        )
        assertNull(
            AqlAutoStartReceiver.shouldAttemptAutoStart(
                action = null,
                hasBluetoothScanPermission = true
            )
        )
    }

    @Test
    fun shouldAttemptAutoStartRespectsUserStoppedFlag() {
        assertNull(
            AqlAutoStartReceiver.shouldAttemptAutoStart(
                action = Intent.ACTION_BOOT_COMPLETED,
                hasBluetoothScanPermission = true,
                isUserStopped = true
            )
        )
        assertNull(
            AqlAutoStartReceiver.shouldAttemptAutoStart(
                action = Intent.ACTION_MY_PACKAGE_REPLACED,
                hasBluetoothScanPermission = true,
                isUserStopped = true
            )
        )
        assertEquals(
            AqlAutoStartReceiver.REASON_BOOT_COMPLETED,
            AqlAutoStartReceiver.shouldAttemptAutoStart(
                action = Intent.ACTION_BOOT_COMPLETED,
                hasBluetoothScanPermission = true,
                isUserStopped = false
            )
        )
        assertEquals(
            AqlAutoStartReceiver.REASON_PACKAGE_REPLACED,
            AqlAutoStartReceiver.shouldAttemptAutoStart(
                action = Intent.ACTION_MY_PACKAGE_REPLACED,
                hasBluetoothScanPermission = true,
                isUserStopped = false
            )
        )
    }

    @Test
    fun stopNotificationActionAndCompanionWakeGatesMatchExpectedConditions() {
        assertTrue(AqlCollectorService.shouldShowStopNotificationAction(hasActiveExcursion = false))
        assertFalse(AqlCollectorService.shouldShowStopNotificationAction(hasActiveExcursion = true))
        assertFalse(AqlCollectorService.shouldAllowCompanionAutoWake(isUserStopped = true))
        assertTrue(AqlCollectorService.shouldAllowCompanionAutoWake(isUserStopped = false))
    }

    @Test
    fun buildResumeNotificationCopyMatchesExpectedReasons() {
        assertEquals(
            "AirSlice paused after reboot" to "Tap to resume passive air quality logging.",
            AqlCollectorService.buildResumeNotificationCopy(AqlAutoStartReceiver.REASON_BOOT_COMPLETED)
        )
        assertEquals(
            "AirSlice paused after app update" to "Tap to resume passive air quality logging.",
            AqlCollectorService.buildResumeNotificationCopy(AqlAutoStartReceiver.REASON_PACKAGE_REPLACED)
        )
        assertEquals(
            "AirSlice passive logging paused" to "Tap to resume air quality monitoring.",
            AqlCollectorService.buildResumeNotificationCopy("companion_device_appeared")
        )
    }

    @Test
    fun formatAssociationLabelFormatsDisplayNameAndMacCleanly() {
        assertEquals(
            "Qingping Air Monitor Lite (58:2D:34:12:AB:CD)",
            CompanionDeviceHelper.formatAssociationLabel("Qingping Air Monitor Lite", "58:2D:34:12:AB:CD")
        )
        assertEquals(
            "Qingping Air Monitor Lite",
            CompanionDeviceHelper.formatAssociationLabel("  Qingping Air Monitor Lite  ", null)
        )
        assertEquals(
            "58:2D:34:12:AB:CD",
            CompanionDeviceHelper.formatAssociationLabel("58:2d:34:12:ab:cd", "58:2D:34:12:AB:CD")
        )
        assertEquals(
            "58:2D:34:12:AB:CD",
            CompanionDeviceHelper.formatAssociationLabel("", "58:2D:34:12:AB:CD")
        )
        assertNull(CompanionDeviceHelper.formatAssociationLabel("  ", "  "))
    }

    @Test
    fun buildManualTripStopSuggestionCopyFormatsNamedAndFallbackPlaces() {
        assertEquals(
            "Back at Home — End manual trip?" to
                "You reconnected to Home Wi-Fi. Your manual trip is still recording.",
            AqlCollectorService.buildManualTripStopSuggestionCopy("  Home  ")
        )
        assertEquals(
            "Back on Saved Wi-Fi — End manual trip?" to
                "You reconnected to a Saved Wi-Fi Place. Your manual trip is still recording.",
            AqlCollectorService.buildManualTripStopSuggestionCopy(null)
        )
        assertEquals(
            "Back on Saved Wi-Fi — End manual trip?" to
                "You reconnected to a Saved Wi-Fi Place. Your manual trip is still recording.",
            AqlCollectorService.buildManualTripStopSuggestionCopy("   ")
        )
    }

    @Test
    fun normalizeBluetoothMacAndSingleDeviceFlagValidateAddresses() {
        assertEquals(
            "58:2D:34:12:AB:BC",
            CompanionDeviceHelper.normalizeBluetoothMac("  58:2d:34:12:ab:bc  ")
        )
        assertTrue(CompanionDeviceHelper.shouldUseSingleDeviceRequest("58:2d:34:12:ab:bc"))

        val invalidAddresses = listOf(
            null,
            "",
            "   ",
            "00:00:00:00:00:00",
            "02:00:00:00:00:00",
            "58:2D:34:12:AB",
            "58-2D-34-12-AB-BC",
            "ZZ:2D:34:12:AB:BC"
        )
        for (addr in invalidAddresses) {
            assertNull("Expected null for '$addr'", CompanionDeviceHelper.normalizeBluetoothMac(addr))
            assertFalse("Expected false for '$addr'", CompanionDeviceHelper.shouldUseSingleDeviceRequest(addr))
            assertNull("Expected null observation MAC for '$addr'", CompanionDeviceHelper.formatPresenceObservationMac(addr))
        }
        assertEquals(
            "C1:0B:80:1D:1F:35",
            CompanionDeviceHelper.formatPresenceObservationMac("c1:0b:80:1d:1f:35")
        )
    }

    @Test
    fun shouldPostProactiveLinkSuggestionChecksAllGates() {
        assertTrue(
            CompanionDeviceHelper.shouldPostProactiveLinkSuggestion(
                isCompanionSupported = true,
                hasExistingAssociations = false,
                isSuggestionSuppressed = false,
                hasNotificationPermission = true,
                isDemoOrScreenshotMode = false,
                liveBleAddress = "58:2d:34:12:ab:bc"
            )
        )
        assertFalse(
            CompanionDeviceHelper.shouldPostProactiveLinkSuggestion(
                isCompanionSupported = false,
                hasExistingAssociations = false,
                isSuggestionSuppressed = false,
                hasNotificationPermission = true,
                isDemoOrScreenshotMode = false,
                liveBleAddress = "58:2D:34:12:AB:BC"
            )
        )
        assertFalse(
            CompanionDeviceHelper.shouldPostProactiveLinkSuggestion(
                isCompanionSupported = true,
                hasExistingAssociations = true,
                isSuggestionSuppressed = false,
                hasNotificationPermission = true,
                isDemoOrScreenshotMode = false,
                liveBleAddress = "58:2D:34:12:AB:BC"
            )
        )
        assertFalse(
            CompanionDeviceHelper.shouldPostProactiveLinkSuggestion(
                isCompanionSupported = true,
                hasExistingAssociations = false,
                isSuggestionSuppressed = true,
                hasNotificationPermission = true,
                isDemoOrScreenshotMode = false,
                liveBleAddress = "58:2D:34:12:AB:BC"
            )
        )
        assertFalse(
            CompanionDeviceHelper.shouldPostProactiveLinkSuggestion(
                isCompanionSupported = true,
                hasExistingAssociations = false,
                isSuggestionSuppressed = false,
                hasNotificationPermission = false,
                isDemoOrScreenshotMode = false,
                liveBleAddress = "58:2D:34:12:AB:BC"
            )
        )
        assertFalse(
            CompanionDeviceHelper.shouldPostProactiveLinkSuggestion(
                isCompanionSupported = true,
                hasExistingAssociations = false,
                isSuggestionSuppressed = false,
                hasNotificationPermission = true,
                isDemoOrScreenshotMode = true,
                liveBleAddress = "58:2D:34:12:AB:BC"
            )
        )
        assertFalse(
            CompanionDeviceHelper.shouldPostProactiveLinkSuggestion(
                isCompanionSupported = true,
                hasExistingAssociations = false,
                isSuggestionSuppressed = false,
                hasNotificationPermission = true,
                isDemoOrScreenshotMode = false,
                liveBleAddress = "00:00:00:00:00:00"
            )
        )
    }

    @Test
    fun shouldEagerlyStartCollectorAfterSystemEventOnlyWhenNoCompanionObserved() {
        assertTrue(AqlAutoStartReceiver.shouldEagerlyStartCollectorAfterSystemEvent(0))
        assertTrue(AqlAutoStartReceiver.shouldEagerlyStartCollectorAfterSystemEvent(-1))
        assertFalse(AqlAutoStartReceiver.shouldEagerlyStartCollectorAfterSystemEvent(1))
        assertFalse(AqlAutoStartReceiver.shouldEagerlyStartCollectorAfterSystemEvent(2))
    }

    private fun baseSleepInput(nowMs: Long = 1_000_000L): AqlCollectorService.CompanionIdleSleepInput =
        AqlCollectorService.CompanionIdleSleepInput(
            hasLinkedCompanionDevice = true,
            collectorState = CollectorState.IDLE_OUT_OF_RANGE,
            hasActiveExcursion = false,
            hasPendingBlipCleanup = false,
            hasBoundUiClients = false,
            isDemoStreamRunning = false,
            isOtaUpgradeInFlight = false,
            hasActiveGattSession = false,
            isInUnprovisionedGattKeepAliveWindow = false,
            isManualExcursionOverride = false,
            nowMs = nowMs,
            idleOutOfRangeSinceMs = nowMs - 300_000L,
            lastUiUnbindMs = 0L,
            serviceStartedAtMs = nowMs - 300_000L,
            lastCompanionAppearedMs = 0L,
            companionDisappearedAtMs = null,
            lastLiveBleHeardMs = nowMs - 400_000L
        )

    @Test
    fun shouldSleepForAbsentCompanionRespectsStatesAndSafetyGates() {
        val base = baseSleepInput()
        assertTrue(AqlCollectorService.shouldSleepForAbsentCompanion(base))

        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(base.copy(hasLinkedCompanionDevice = false)))
        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(base.copy(collectorState = CollectorState.STATIONARY_KNOWN_AP)))
        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(base.copy(collectorState = CollectorState.FIELD_EXCURSION_ACTIVE)))
        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(base.copy(collectorState = CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED)))

        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(base.copy(hasActiveExcursion = true)))
        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(base.copy(hasPendingBlipCleanup = true)))
        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(base.copy(hasBoundUiClients = true)))
        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(base.copy(isDemoStreamRunning = true)))
        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(base.copy(isOtaUpgradeInFlight = true)))
        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(base.copy(hasActiveGattSession = true)))
        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(base.copy(isInUnprovisionedGattKeepAliveWindow = true)))
        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(base.copy(isManualExcursionOverride = true)))
        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(base.copy(idleOutOfRangeSinceMs = null)))
    }

    @Test
    fun shouldSleepForAbsentCompanionAppliesGraceWindows() {
        val now = 1_000_000L

        // Cold-start (no live BLE heard yet): 60s grace
        val coldJustStarted = baseSleepInput(now).copy(
            idleOutOfRangeSinceMs = now - 59_000L,
            serviceStartedAtMs = now - 59_000L,
            lastLiveBleHeardMs = 0L
        )
        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(coldJustStarted))
        assertTrue(
            AqlCollectorService.shouldSleepForAbsentCompanion(
                coldJustStarted.copy(
                    idleOutOfRangeSinceMs = now - 60_000L,
                    serviceStartedAtMs = now - 60_000L
                )
            )
        )

        // Normal BLE-silence fallback: 180s grace when OS hasn't reported disappearance
        val silentBeforeGrace = baseSleepInput(now).copy(
            idleOutOfRangeSinceMs = now - 179_000L,
            lastLiveBleHeardMs = now - 270_000L,
            companionDisappearedAtMs = null
        )
        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(silentBeforeGrace))
        assertTrue(
            AqlCollectorService.shouldSleepForAbsentCompanion(
                silentBeforeGrace.copy(idleOutOfRangeSinceMs = now - 180_000L)
            )
        )

        // Explicit OS disappearance >= lastLiveBleHeardMs: 60s grace
        val disappearedAfterLastBle = baseSleepInput(now).copy(
            idleOutOfRangeSinceMs = now - 60_000L,
            lastLiveBleHeardMs = now - 150_000L,
            companionDisappearedAtMs = now - 70_000L
        )
        assertTrue(AqlCollectorService.shouldSleepForAbsentCompanion(disappearedAfterLastBle))
        assertFalse(
            AqlCollectorService.shouldSleepForAbsentCompanion(
                disappearedAfterLastBle.copy(idleOutOfRangeSinceMs = now - 59_000L)
            )
        )

        // Stale OS disappearance older than lastLiveBleHeardMs falls back to 180s grace
        val staleDisappeared = disappearedAfterLastBle.copy(
            idleOutOfRangeSinceMs = now - 120_000L,
            lastLiveBleHeardMs = now - 210_000L,
            companionDisappearedAtMs = now - 220_000L
        )
        assertFalse(AqlCollectorService.shouldSleepForAbsentCompanion(staleDisappeared))
        assertTrue(
            AqlCollectorService.shouldSleepForAbsentCompanion(
                staleDisappeared.copy(idleOutOfRangeSinceMs = now - 180_000L)
            )
        )

        // Recent UI unbind or recent companion-appeared wake resets grace countdown
        assertFalse(
            AqlCollectorService.shouldSleepForAbsentCompanion(
                baseSleepInput(now).copy(lastUiUnbindMs = now - 30_000L)
            )
        )
        assertFalse(
            AqlCollectorService.shouldSleepForAbsentCompanion(
                baseSleepInput(now).copy(lastCompanionAppearedMs = now - 30_000L)
            )
        )
    }

    @Test
    fun chooseBleScanModeAdaptsToStateAndDiscoveryNeeds() {
        assertEquals(
            AqlCollectorService.BatteryScanProfile.BALANCED,
            AqlCollectorService.BatteryScanProfile.fromId(null, legacyPreferMaxSamples = false)
        )
        assertEquals(
            AqlCollectorService.BatteryScanProfile.MAX_SAMPLES,
            AqlCollectorService.BatteryScanProfile.fromId(null, legacyPreferMaxSamples = true)
        )
        assertEquals(
            AqlCollectorService.BatteryScanProfile.BATTERY_SAVER,
            AqlCollectorService.BatteryScanProfile.fromId("battery_saver", legacyPreferMaxSamples = true)
        )

        assertEquals(
            ScanSettings.SCAN_MODE_LOW_LATENCY,
            AqlCollectorService.chooseBleScanMode(
                strictFdcdFilterEnabled = false,
                collectorState = CollectorState.IDLE_OUT_OF_RANGE,
                hasActiveGattOrOta = false,
                needsActiveUnprovisionedGattDiscovery = false,
                isRecentCompanionWake = false
            )
        )
        assertEquals(
            ScanSettings.SCAN_MODE_LOW_LATENCY,
            AqlCollectorService.chooseBleScanMode(
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                hasActiveGattOrOta = true,
                needsActiveUnprovisionedGattDiscovery = false,
                isRecentCompanionWake = false
            )
        )
        assertEquals(
            ScanSettings.SCAN_MODE_LOW_LATENCY,
            AqlCollectorService.chooseBleScanMode(
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                hasActiveGattOrOta = false,
                needsActiveUnprovisionedGattDiscovery = true,
                isRecentCompanionWake = false
            )
        )
        assertEquals(
            ScanSettings.SCAN_MODE_LOW_POWER,
            AqlCollectorService.chooseBleScanMode(
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.IDLE_OUT_OF_RANGE,
                hasActiveGattOrOta = false,
                needsActiveUnprovisionedGattDiscovery = false,
                isRecentCompanionWake = false
            )
        )
        assertEquals(
            ScanSettings.SCAN_MODE_BALANCED,
            AqlCollectorService.chooseBleScanMode(
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.IDLE_OUT_OF_RANGE,
                hasActiveGattOrOta = false,
                needsActiveUnprovisionedGattDiscovery = false,
                isRecentCompanionWake = true
            )
        )
        for (activeState in listOf(
            CollectorState.STATIONARY_KNOWN_AP,
            CollectorState.FIELD_EXCURSION_ACTIVE,
            CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED
        )) {
            assertEquals(
                ScanSettings.SCAN_MODE_BALANCED,
                AqlCollectorService.chooseBleScanMode(
                    strictFdcdFilterEnabled = true,
                    collectorState = activeState,
                    hasActiveGattOrOta = false,
                    needsActiveUnprovisionedGattDiscovery = false,
                    isRecentCompanionWake = false,
                    isExternalPowerConnected = false,
                    batteryScanProfile = AqlCollectorService.BatteryScanProfile.BALANCED
                )
            )
            assertEquals(
                ScanSettings.SCAN_MODE_LOW_LATENCY,
                AqlCollectorService.chooseBleScanMode(
                    strictFdcdFilterEnabled = true,
                    collectorState = activeState,
                    hasActiveGattOrOta = false,
                    needsActiveUnprovisionedGattDiscovery = false,
                    isRecentCompanionWake = false,
                    isExternalPowerConnected = true
                )
            )
            assertEquals(
                ScanSettings.SCAN_MODE_LOW_LATENCY,
                AqlCollectorService.chooseBleScanMode(
                    strictFdcdFilterEnabled = true,
                    collectorState = activeState,
                    hasActiveGattOrOta = false,
                    needsActiveUnprovisionedGattDiscovery = false,
                    isRecentCompanionWake = false,
                    isExternalPowerConnected = false,
                    batteryScanProfile = AqlCollectorService.BatteryScanProfile.MAX_SAMPLES
                )
            )
        }

        // BATTERY_SAVER uses LOW_POWER when STATIONARY_KNOWN_AP & UI unbound, BALANCED when bound or on a trip
        assertEquals(
            ScanSettings.SCAN_MODE_LOW_POWER,
            AqlCollectorService.chooseBleScanMode(
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                hasActiveGattOrOta = false,
                needsActiveUnprovisionedGattDiscovery = false,
                isRecentCompanionWake = false,
                isExternalPowerConnected = false,
                batteryScanProfile = AqlCollectorService.BatteryScanProfile.BATTERY_SAVER,
                hasBoundUiClients = false
            )
        )
        assertEquals(
            ScanSettings.SCAN_MODE_BALANCED,
            AqlCollectorService.chooseBleScanMode(
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                hasActiveGattOrOta = false,
                needsActiveUnprovisionedGattDiscovery = false,
                isRecentCompanionWake = false,
                isExternalPowerConnected = false,
                batteryScanProfile = AqlCollectorService.BatteryScanProfile.BATTERY_SAVER,
                hasBoundUiClients = true
            )
        )
        assertEquals(
            ScanSettings.SCAN_MODE_BALANCED,
            AqlCollectorService.chooseBleScanMode(
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.FIELD_EXCURSION_ACTIVE,
                hasActiveGattOrOta = false,
                needsActiveUnprovisionedGattDiscovery = false,
                isRecentCompanionWake = false,
                isExternalPowerConnected = false,
                batteryScanProfile = AqlCollectorService.BatteryScanProfile.BATTERY_SAVER,
                hasBoundUiClients = false
            )
        )

        assertEquals(
            ScanSettings.SCAN_MODE_LOW_POWER,
            AqlCollectorService.chooseBleScanMode(
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.IDLE_OUT_OF_RANGE,
                hasActiveGattOrOta = false,
                needsActiveUnprovisionedGattDiscovery = false,
                isRecentCompanionWake = false,
                isExternalPowerConnected = true,
                batteryScanProfile = AqlCollectorService.BatteryScanProfile.MAX_SAMPLES
            )
        )
        assertEquals(
            ScanSettings.SCAN_MODE_LOW_LATENCY,
            AqlCollectorService.chooseBleScanMode(
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.IDLE_OUT_OF_RANGE,
                hasActiveGattOrOta = false,
                needsActiveUnprovisionedGattDiscovery = false,
                isRecentCompanionWake = true,
                isExternalPowerConnected = true
            )
        )
        assertEquals(
            ScanSettings.SCAN_MODE_LOW_LATENCY,
            AqlCollectorService.chooseBleScanMode(
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.IDLE_OUT_OF_RANGE,
                hasActiveGattOrOta = false,
                needsActiveUnprovisionedGattDiscovery = false,
                isRecentCompanionWake = true,
                isExternalPowerConnected = false,
                batteryScanProfile = AqlCollectorService.BatteryScanProfile.MAX_SAMPLES
            )
        )

        // Conditional 0xFE95 scan filter gating
        assertFalse(
            AqlCollectorService.shouldIncludeFe95ScanFilter(
                hasActiveGattOrOta = false,
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                keepAliveStrategy = AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP,
                isConfirmedPassiveBroadcast = true
            )
        )
        assertFalse(
            AqlCollectorService.shouldIncludeFe95ScanFilter(
                hasActiveGattOrOta = false,
                collectorState = CollectorState.FIELD_EXCURSION_ACTIVE,
                keepAliveStrategy = AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE,
                isConfirmedPassiveBroadcast = false
            )
        )
        assertTrue(
            AqlCollectorService.shouldIncludeFe95ScanFilter(
                hasActiveGattOrOta = false,
                collectorState = CollectorState.IDLE_OUT_OF_RANGE,
                keepAliveStrategy = AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE,
                isConfirmedPassiveBroadcast = true
            )
        )
        assertTrue(
            AqlCollectorService.shouldIncludeFe95ScanFilter(
                hasActiveGattOrOta = true,
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                keepAliveStrategy = AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE,
                isConfirmedPassiveBroadcast = true
            )
        )
        assertTrue(
            AqlCollectorService.shouldIncludeFe95ScanFilter(
                hasActiveGattOrOta = false,
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                keepAliveStrategy = AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP,
                isConfirmedPassiveBroadcast = false
            )
        )
    }

    @Test
    fun shouldRestartBleScanAvoidsTwoMinuteChurnWhenIdle() {
        assertNull(
            AqlCollectorService.shouldRestartBleScan(
                isScanning = false,
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                msSinceStart = 300_000L,
                msSinceAnyResult = 300_000L
            )
        )
        assertEquals(
            "broad_refresh",
            AqlCollectorService.shouldRestartBleScan(
                isScanning = true,
                strictFdcdFilterEnabled = false,
                collectorState = CollectorState.IDLE_OUT_OF_RANGE,
                msSinceStart = 4 * 60_000L,
                msSinceAnyResult = 10_000L
            )
        )
        // In strict IDLE_OUT_OF_RANGE, do NOT restart at 2m; only refresh at 15m
        assertNull(
            AqlCollectorService.shouldRestartBleScan(
                isScanning = true,
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.IDLE_OUT_OF_RANGE,
                msSinceStart = 120_000L,
                msSinceAnyResult = 120_000L
            )
        )
        assertEquals(
            "idle_refresh",
            AqlCollectorService.shouldRestartBleScan(
                isScanning = true,
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.IDLE_OUT_OF_RANGE,
                msSinceStart = 15 * 60_000L,
                msSinceAnyResult = 15 * 60_000L
            )
        )
        assertEquals(
            "no_results",
            AqlCollectorService.shouldRestartBleScan(
                isScanning = true,
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                msSinceStart = 120_000L,
                msSinceAnyResult = 60_000L
            )
        )
        assertNull(
            AqlCollectorService.shouldRestartBleScan(
                isScanning = true,
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                msSinceStart = 120_000L,
                msSinceAnyResult = 59_000L
            )
        )
        // Batched scans tolerate Deep Doze alarm deferrals up to 180s before restarting.
        assertNull(
            AqlCollectorService.shouldRestartBleScan(
                isScanning = true,
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                msSinceStart = 240_000L,
                msSinceAnyResult = 60_000L,
                activeReportDelayMs = 10_000L
            )
        )
        assertNull(
            AqlCollectorService.shouldRestartBleScan(
                isScanning = true,
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                msSinceStart = 240_000L,
                msSinceAnyResult = 179_000L,
                activeReportDelayMs = 10_000L
            )
        )
        assertEquals(
            "no_results",
            AqlCollectorService.shouldRestartBleScan(
                isScanning = true,
                strictFdcdFilterEnabled = true,
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                msSinceStart = 240_000L,
                msSinceAnyResult = 180_000L,
                activeReportDelayMs = 10_000L
            )
        )
    }

    @Test
    fun buildCompanionLinkSuggestionCopyFormatsNamedAndUnnamedMonitors() {
        assertEquals(
            "Link Qingping Air Monitor Lite for battery savings?" to
                "Tap to link Qingping Air Monitor Lite (58:2D:34:12:AB:BC). AirSlice will sleep when it's away and auto-resume when nearby.",
            AqlCollectorService.buildCompanionLinkSuggestionCopy("  Qingping Air Monitor Lite  ", "58:2D:34:12:AB:BC")
        )
        assertEquals(
            "Link 58:2D:34:12:AB:BC for battery savings?" to
                "Tap to link 58:2D:34:12:AB:BC. AirSlice will sleep when it's away and auto-resume when nearby.",
            AqlCollectorService.buildCompanionLinkSuggestionCopy(null, "58:2D:34:12:AB:BC")
        )
        assertEquals(
            "Link 58:2D:34:12:AB:BC for battery savings?" to
                "Tap to link 58:2D:34:12:AB:BC. AirSlice will sleep when it's away and auto-resume when nearby.",
            AqlCollectorService.buildCompanionLinkSuggestionCopy("   ", "58:2D:34:12:AB:BC")
        )
        assertEquals(
            "Link 58:2D:34:12:AB:BC for battery savings?" to
                "Tap to link 58:2D:34:12:AB:BC. AirSlice will sleep when it's away and auto-resume when nearby.",
            AqlCollectorService.buildCompanionLinkSuggestionCopy("58:2d:34:12:ab:bc", "58:2D:34:12:AB:BC")
        )
    }

    @Test
    fun resolveExitConfirmationModeExposesStopOptionOnlyWhenIdleUnlinkedAndNoTrip() {
        assertEquals(
            ExitConfirmationMode.IDLE_CAN_STOP_SERVICE,
            MainActivity.resolveExitConfirmationMode(
                collectorState = CollectorState.IDLE_OUT_OF_RANGE,
                hasActiveExcursion = false,
                hasLinkedCompanionDevice = false,
                isDemoStreamRunning = false
            )
        )

        assertEquals(
            ExitConfirmationMode.ACTIVE_TRIP,
            MainActivity.resolveExitConfirmationMode(
                collectorState = CollectorState.IDLE_OUT_OF_RANGE,
                hasActiveExcursion = true,
                hasLinkedCompanionDevice = false,
                isDemoStreamRunning = false
            )
        )
        assertEquals(
            ExitConfirmationMode.ACTIVE_TRIP,
            MainActivity.resolveExitConfirmationMode(
                collectorState = CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED,
                hasActiveExcursion = true,
                hasLinkedCompanionDevice = true,
                isDemoStreamRunning = true
            )
        )

        assertEquals(
            ExitConfirmationMode.MONITOR_IN_RANGE,
            MainActivity.resolveExitConfirmationMode(
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                hasActiveExcursion = false,
                hasLinkedCompanionDevice = false,
                isDemoStreamRunning = false
            )
        )
        assertEquals(
            ExitConfirmationMode.MONITOR_IN_RANGE,
            MainActivity.resolveExitConfirmationMode(
                collectorState = CollectorState.FIELD_EXCURSION_ACTIVE,
                hasActiveExcursion = false,
                hasLinkedCompanionDevice = false,
                isDemoStreamRunning = false
            )
        )
        assertEquals(
            ExitConfirmationMode.MONITOR_IN_RANGE,
            MainActivity.resolveExitConfirmationMode(
                collectorState = CollectorState.IDLE_OUT_OF_RANGE,
                hasActiveExcursion = false,
                hasLinkedCompanionDevice = false,
                isDemoStreamRunning = true
            )
        )

        assertEquals(
            ExitConfirmationMode.COMPANION_LINKED_IDLE,
            MainActivity.resolveExitConfirmationMode(
                collectorState = CollectorState.IDLE_OUT_OF_RANGE,
                hasActiveExcursion = false,
                hasLinkedCompanionDevice = true,
                isDemoStreamRunning = false
            )
        )
    }

    @Test
    fun parseWifiIdentityHandlesNormalRedactedAndBlankValues() {
        val normal = AqlCollectorService.parseWifiIdentity("\"YarnHQ\"", "aa:bb:cc:dd:ee:ff")
        assertEquals("YarnHQ", normal.ssid)
        assertEquals("aa:bb:cc:dd:ee:ff", normal.bssid)
        assertFalse(normal.isIdentityRedacted)

        val redacted = AqlCollectorService.parseWifiIdentity("<unknown ssid>", "02:00:00:00:00:00")
        assertNull(redacted.ssid)
        assertNull(redacted.bssid)
        assertTrue(redacted.isIdentityRedacted)

        val blank = AqlCollectorService.parseWifiIdentity("  ", null)
        assertNull(blank.ssid)
        assertNull(blank.bssid)
        assertFalse(blank.isIdentityRedacted)
    }

    @Test
    fun resolveWifiContextHandlesRedactionHandoffAndDisconnect() {
        val redacted = AqlCollectorService.WifiNetworkIdentity(null, null, isIdentityRedacted = true)
        val yarnHq = AqlCollectorService.WifiNetworkIdentity("YarnHQ", "11:22:33:44:55:66", isIdentityRedacted = false)

        // Redacted Wi-Fi when OS blocks background identity -> RESTRICTED_BY_OS (connected, not disconnected)
        val restrictedCtx = AqlCollectorService.resolveWifiContext(
            activeNetworks = listOf(redacted),
            fallbackIdentity = redacted,
            hasActiveWifiTransport = true,
            canReadWifiIdentityInCurrentState = false
        )
        assertTrue(restrictedCtx.isWifiConnected)
        assertNull(restrictedCtx.ssid)
        assertEquals(ExcursionStateMachine.WifiIdentityAccessState.RESTRICTED_BY_OS, restrictedCtx.wifiIdentityAccessState)

        // Redacted Wi-Fi when permission/FGS is available -> TRANSIENT_UNKNOWN
        val transientCtx = AqlCollectorService.resolveWifiContext(
            activeNetworks = listOf(redacted),
            fallbackIdentity = null,
            hasActiveWifiTransport = true,
            canReadWifiIdentityInCurrentState = true
        )
        assertTrue(transientCtx.isWifiConnected)
        assertNull(transientCtx.ssid)
        assertEquals(ExcursionStateMachine.WifiIdentityAccessState.TRANSIENT_UNKNOWN, transientCtx.wifiIdentityAccessState)

        // STA+STA multi-network handoff: old redacted network + new YarnHQ network -> resolves YarnHQ
        val handoffCtx = AqlCollectorService.resolveWifiContext(
            activeNetworks = listOf(redacted, yarnHq),
            fallbackIdentity = null,
            hasActiveWifiTransport = true,
            canReadWifiIdentityInCurrentState = true
        )
        assertTrue(handoffCtx.isWifiConnected)
        assertEquals("YarnHQ", handoffCtx.ssid)
        assertEquals("11:22:33:44:55:66", handoffCtx.bssid)
        assertEquals(ExcursionStateMachine.WifiIdentityAccessState.AVAILABLE, handoffCtx.wifiIdentityAccessState)

        // True disconnect: no active networks, no active Wi-Fi transport -> disconnected + AVAILABLE
        val disconnectedCtx = AqlCollectorService.resolveWifiContext(
            activeNetworks = emptyList(),
            fallbackIdentity = redacted,
            hasActiveWifiTransport = false,
            canReadWifiIdentityInCurrentState = false
        )
        assertFalse(disconnectedCtx.isWifiConnected)
        assertNull(disconnectedCtx.ssid)
        assertEquals(ExcursionStateMachine.WifiIdentityAccessState.AVAILABLE, disconnectedCtx.wifiIdentityAccessState)

        // Active Wi-Fi transport even before callback populates activeNetworks -> still treated as connected
        val postReregisterCtx = AqlCollectorService.resolveWifiContext(
            activeNetworks = emptyList(),
            fallbackIdentity = redacted,
            hasActiveWifiTransport = true,
            canReadWifiIdentityInCurrentState = false
        )
        assertTrue(postReregisterCtx.isWifiConnected)
        assertEquals(ExcursionStateMachine.WifiIdentityAccessState.RESTRICTED_BY_OS, postReregisterCtx.wifiIdentityAccessState)
    }

    @Test
    fun gpsAndBackgroundLocationHelpersEnforceCapabilityAndUpgradeGates() {
        assertFalse(AqlCollectorService.shouldAllowGpsCollection(hasFineLocation = false, hasLocationForegroundCapability = false))
        assertFalse(AqlCollectorService.shouldAllowGpsCollection(hasFineLocation = true, hasLocationForegroundCapability = false))
        assertFalse(AqlCollectorService.shouldAllowGpsCollection(hasFineLocation = false, hasLocationForegroundCapability = true))
        assertTrue(AqlCollectorService.shouldAllowGpsCollection(hasFineLocation = true, hasLocationForegroundCapability = true))

        assertFalse(AqlCollectorService.needsBackgroundLocationUpgrade(hasFineLocation = false, hasBackgroundLocation = false))
        assertTrue(AqlCollectorService.needsBackgroundLocationUpgrade(hasFineLocation = true, hasBackgroundLocation = false))
        assertFalse(AqlCollectorService.needsBackgroundLocationUpgrade(hasFineLocation = true, hasBackgroundLocation = true))
    }

    @Test
    fun shouldPostRestrictedWifiTripInterruptedNotificationChecksAllGates() {
        assertTrue(
            AqlCollectorService.shouldPostRestrictedWifiTripInterruptedNotification(
                hasBackgroundLocation = false,
                hasNotificationPermission = true,
                isDemoOrScreenshotMode = false
            )
        )
        assertFalse(
            AqlCollectorService.shouldPostRestrictedWifiTripInterruptedNotification(
                hasBackgroundLocation = true,
                hasNotificationPermission = true,
                isDemoOrScreenshotMode = false
            )
        )
        assertFalse(
            AqlCollectorService.shouldPostRestrictedWifiTripInterruptedNotification(
                hasBackgroundLocation = false,
                hasNotificationPermission = false,
                isDemoOrScreenshotMode = false
            )
        )
        assertFalse(
            AqlCollectorService.shouldPostRestrictedWifiTripInterruptedNotification(
                hasBackgroundLocation = false,
                hasNotificationPermission = true,
                isDemoOrScreenshotMode = true
            )
        )
    }

    @Test
    fun shouldRequestLocationForegroundServiceTypeGuardsBackgroundStartsWithoutBgLocation() {
        // Missing fine location -> always false
        assertFalse(
            AqlCollectorService.shouldRequestLocationForegroundServiceType(
                hasFineLocation = false,
                hasBackgroundLocation = true,
                hasBoundUiClients = true,
                startReason = "activity",
                alreadyHasLocationForegroundCapability = true
            )
        )

        // Background starts with only while-in-use location and no bound UI / prior capability -> false
        for (bgReason in listOf("companion_device_appeared", "companion_presence_event", "boot_completed", "sticky_restart")) {
            assertFalse(
                "Expected false for background startReason=$bgReason",
                AqlCollectorService.shouldRequestLocationForegroundServiceType(
                    hasFineLocation = true,
                    hasBackgroundLocation = false,
                    hasBoundUiClients = false,
                    startReason = bgReason,
                    alreadyHasLocationForegroundCapability = false
                )
            )
        }

        // Foreground starts or bound UI with fine-only location -> true
        for (fgReason in listOf("activity", "client_bind", "permission_change")) {
            assertTrue(
                "Expected true for foreground startReason=$fgReason",
                AqlCollectorService.shouldRequestLocationForegroundServiceType(
                    hasFineLocation = true,
                    hasBackgroundLocation = false,
                    hasBoundUiClients = false,
                    startReason = fgReason,
                    alreadyHasLocationForegroundCapability = false
                )
            )
        }
        assertTrue(
            AqlCollectorService.shouldRequestLocationForegroundServiceType(
                hasFineLocation = true,
                hasBackgroundLocation = false,
                hasBoundUiClients = true,
                startReason = "companion_device_appeared",
                alreadyHasLocationForegroundCapability = false
            )
        )

        // Background start with background location granted -> true
        assertTrue(
            AqlCollectorService.shouldRequestLocationForegroundServiceType(
                hasFineLocation = true,
                hasBackgroundLocation = true,
                hasBoundUiClients = false,
                startReason = "companion_device_appeared",
                alreadyHasLocationForegroundCapability = false
            )
        )

        // Ongoing FGS that already holds location capability -> true
        assertTrue(
            AqlCollectorService.shouldRequestLocationForegroundServiceType(
                hasFineLocation = true,
                hasBackgroundLocation = false,
                hasBoundUiClients = false,
                startReason = "gps_start",
                alreadyHasLocationForegroundCapability = true
            )
        )
    }

    @Test
    fun backgroundLocationStatusActionAndAutoPromptGatesMatchConditions() {
        assertTrue(
            AqlCollectorService.shouldShowBackgroundLocationStatusAction(
                wifiIdentityAccessState = ExcursionStateMachine.WifiIdentityAccessState.RESTRICTED_BY_OS,
                hasFineLocation = true,
                hasBackgroundLocation = false
            )
        )
        assertFalse(
            AqlCollectorService.shouldShowBackgroundLocationStatusAction(
                wifiIdentityAccessState = ExcursionStateMachine.WifiIdentityAccessState.AVAILABLE,
                hasFineLocation = true,
                hasBackgroundLocation = false
            )
        )
        assertFalse(
            AqlCollectorService.shouldShowBackgroundLocationStatusAction(
                wifiIdentityAccessState = ExcursionStateMachine.WifiIdentityAccessState.TRANSIENT_UNKNOWN,
                hasFineLocation = true,
                hasBackgroundLocation = false
            )
        )
        assertFalse(
            AqlCollectorService.shouldShowBackgroundLocationStatusAction(
                wifiIdentityAccessState = ExcursionStateMachine.WifiIdentityAccessState.RESTRICTED_BY_OS,
                hasFineLocation = false,
                hasBackgroundLocation = false
            )
        )
        assertFalse(
            AqlCollectorService.shouldShowBackgroundLocationStatusAction(
                wifiIdentityAccessState = ExcursionStateMachine.WifiIdentityAccessState.RESTRICTED_BY_OS,
                hasFineLocation = true,
                hasBackgroundLocation = true
            )
        )

        assertTrue(
            AqlCollectorService.shouldShowAutoBackgroundLocationPrompt(
                encounteredRestriction = true,
                hasFineLocation = true,
                hasBackgroundLocation = false,
                isPromptSuppressed = false,
                isDemoOrScreenshotMode = false
            )
        )
        assertFalse(
            AqlCollectorService.shouldShowAutoBackgroundLocationPrompt(
                encounteredRestriction = false,
                hasFineLocation = true,
                hasBackgroundLocation = false,
                isPromptSuppressed = false,
                isDemoOrScreenshotMode = false
            )
        )
        assertFalse(
            AqlCollectorService.shouldShowAutoBackgroundLocationPrompt(
                encounteredRestriction = true,
                hasFineLocation = false,
                hasBackgroundLocation = false,
                isPromptSuppressed = false,
                isDemoOrScreenshotMode = false
            )
        )
        assertFalse(
            AqlCollectorService.shouldShowAutoBackgroundLocationPrompt(
                encounteredRestriction = true,
                hasFineLocation = true,
                hasBackgroundLocation = true,
                isPromptSuppressed = false,
                isDemoOrScreenshotMode = false
            )
        )
        assertFalse(
            AqlCollectorService.shouldShowAutoBackgroundLocationPrompt(
                encounteredRestriction = true,
                hasFineLocation = true,
                hasBackgroundLocation = false,
                isPromptSuppressed = true,
                isDemoOrScreenshotMode = false
            )
        )
        assertFalse(
            AqlCollectorService.shouldShowAutoBackgroundLocationPrompt(
                encounteredRestriction = true,
                hasFineLocation = true,
                hasBackgroundLocation = false,
                isPromptSuppressed = false,
                isDemoOrScreenshotMode = true
            )
        )
    }

    @Test
    fun shouldPersistOngoingExcursionEndCoalescesByStateAndForcesWhenRequested() {
        // First persist for a new excursion ID always runs
        assertTrue(
            AqlCollectorService.shouldPersistOngoingExcursionEnd(
                excursionId = 42L,
                latestSampleEpochSec = 1_000L,
                lastPersistedExcursionId = null,
                lastPersistedEpochSec = 0L,
                hasBoundUiClients = false
            )
        )
        // Non-advancing sample timestamp is skipped even if >= interval elapsed since something else
        assertFalse(
            AqlCollectorService.shouldPersistOngoingExcursionEnd(
                excursionId = 42L,
                latestSampleEpochSec = 1_000L,
                lastPersistedExcursionId = 42L,
                lastPersistedEpochSec = 1_000L,
                hasBoundUiClients = true
            )
        )
        // Background interval: suppressed < 30s, persisted >= 30s
        assertFalse(
            AqlCollectorService.shouldPersistOngoingExcursionEnd(
                excursionId = 42L,
                latestSampleEpochSec = 1_029L,
                lastPersistedExcursionId = 42L,
                lastPersistedEpochSec = 1_000L,
                hasBoundUiClients = false
            )
        )
        assertTrue(
            AqlCollectorService.shouldPersistOngoingExcursionEnd(
                excursionId = 42L,
                latestSampleEpochSec = 1_030L,
                lastPersistedExcursionId = 42L,
                lastPersistedEpochSec = 1_000L,
                hasBoundUiClients = false
            )
        )
        // Foreground UI bound interval: suppressed < 15s, persisted >= 15s
        assertFalse(
            AqlCollectorService.shouldPersistOngoingExcursionEnd(
                excursionId = 42L,
                latestSampleEpochSec = 1_014L,
                lastPersistedExcursionId = 42L,
                lastPersistedEpochSec = 1_000L,
                hasBoundUiClients = true
            )
        )
        assertTrue(
            AqlCollectorService.shouldPersistOngoingExcursionEnd(
                excursionId = 42L,
                latestSampleEpochSec = 1_015L,
                lastPersistedExcursionId = 42L,
                lastPersistedEpochSec = 1_000L,
                hasBoundUiClients = true
            )
        )
        // Forced flush overrides interval even for 1s advance
        assertTrue(
            AqlCollectorService.shouldPersistOngoingExcursionEnd(
                excursionId = 42L,
                latestSampleEpochSec = 1_001L,
                lastPersistedExcursionId = 42L,
                lastPersistedEpochSec = 1_000L,
                hasBoundUiClients = false,
                force = true
            )
        )
    }

    @Test
    fun shouldRefreshWifiContextOnPacketUsesCallbackCacheAndTransientRetryWindow() {
        assertTrue(
            AqlCollectorService.shouldRefreshWifiContextOnPacket(
                hasCachedContext = false,
                hasRegisteredCallback = true,
                cachedAccessState = ExcursionStateMachine.WifiIdentityAccessState.AVAILABLE,
                msSinceLastResolve = 0L
            )
        )
        assertTrue(
            AqlCollectorService.shouldRefreshWifiContextOnPacket(
                hasCachedContext = true,
                hasRegisteredCallback = false,
                cachedAccessState = ExcursionStateMachine.WifiIdentityAccessState.AVAILABLE,
                msSinceLastResolve = 500L
            )
        )
        // TRANSIENT_UNKNOWN retries after 5s
        assertFalse(
            AqlCollectorService.shouldRefreshWifiContextOnPacket(
                hasCachedContext = true,
                hasRegisteredCallback = true,
                cachedAccessState = ExcursionStateMachine.WifiIdentityAccessState.TRANSIENT_UNKNOWN,
                msSinceLastResolve = 4_999L
            )
        )
        assertTrue(
            AqlCollectorService.shouldRefreshWifiContextOnPacket(
                hasCachedContext = true,
                hasRegisteredCallback = true,
                cachedAccessState = ExcursionStateMachine.WifiIdentityAccessState.TRANSIENT_UNKNOWN,
                msSinceLastResolve = 5_000L
            )
        )
        // AVAILABLE and RESTRICTED_BY_OS use 30s fallback poll cadence
        for (state in listOf(
            ExcursionStateMachine.WifiIdentityAccessState.AVAILABLE,
            ExcursionStateMachine.WifiIdentityAccessState.RESTRICTED_BY_OS
        )) {
            assertFalse(
                AqlCollectorService.shouldRefreshWifiContextOnPacket(
                    hasCachedContext = true,
                    hasRegisteredCallback = true,
                    cachedAccessState = state,
                    msSinceLastResolve = 29_999L
                )
            )
            assertTrue(
                AqlCollectorService.shouldRefreshWifiContextOnPacket(
                    hasCachedContext = true,
                    hasRegisteredCallback = true,
                    cachedAccessState = state,
                    msSinceLastResolve = 30_000L
                )
            )
        }
    }

    @Test
    fun notificationThrottlingGatesMetricChurnWhileScreenOff() {
        val baseKey = AqlCollectorService.StatusNotificationKey(
            title = "At Home • GPS Off",
            body = "CO2: 650 ppm • PM2.5: 3",
            hasActiveExcursion = false,
            showRequestBackgroundLocationAction = false
        )
        val bodyChangedKey = baseKey.copy(body = "CO2: 655 ppm • PM2.5: 3")
        val titleChangedKey = baseKey.copy(title = "On a Trip • GPS Active", hasActiveExcursion = true)
        val actionChangedKey = baseKey.copy(showRequestBackgroundLocationAction = true)

        assertTrue(
            AqlCollectorService.shouldPostStatusNotificationUpdate(
                previousKey = null,
                newKey = baseKey,
                isScreenInteractive = false
            )
        )
        assertFalse(
            AqlCollectorService.shouldPostStatusNotificationUpdate(
                previousKey = baseKey,
                newKey = baseKey,
                isScreenInteractive = true
            )
        )
        assertFalse(
            AqlCollectorService.shouldPostStatusNotificationUpdate(
                previousKey = baseKey,
                newKey = bodyChangedKey,
                isScreenInteractive = false
            )
        )
        assertTrue(
            AqlCollectorService.shouldPostStatusNotificationUpdate(
                previousKey = baseKey,
                newKey = bodyChangedKey,
                isScreenInteractive = true
            )
        )
        assertTrue(
            AqlCollectorService.shouldPostStatusNotificationUpdate(
                previousKey = baseKey,
                newKey = bodyChangedKey,
                isScreenInteractive = false,
                force = true
            )
        )
        assertTrue(
            AqlCollectorService.shouldPostStatusNotificationUpdate(
                previousKey = baseKey,
                newKey = titleChangedKey,
                isScreenInteractive = false
            )
        )
        assertTrue(
            AqlCollectorService.shouldPostStatusNotificationUpdate(
                previousKey = baseKey,
                newKey = actionChangedKey,
                isScreenInteractive = false
            )
        )

        assertFalse(
            AqlCollectorService.shouldPostSilentAlertUpdate(
                isScreenInteractive = false,
                msSinceLastSilentUpdate = 60_000L
            )
        )
        assertFalse(
            AqlCollectorService.shouldPostSilentAlertUpdate(
                isScreenInteractive = true,
                msSinceLastSilentUpdate = 9_999L
            )
        )
        assertTrue(
            AqlCollectorService.shouldPostSilentAlertUpdate(
                isScreenInteractive = true,
                msSinceLastSilentUpdate = 10_000L
            )
        )
    }

    @Test
    fun chooseBleScanReportDelayMsAndBatchTimestampReconstructionEnforceGates() {
        fun delayFor(
            isOffloadedBatchingSupported: Boolean = true,
            strictFdcdFilterEnabled: Boolean = true,
            collectorState: CollectorState = CollectorState.STATIONARY_KNOWN_AP,
            hasActiveGattOrOta: Boolean = false,
            needsActiveUnprovisionedGattDiscovery: Boolean = false,
            isRecentCompanionWake: Boolean = false,
            isExternalPowerConnected: Boolean = false,
            batteryScanProfile: AqlCollectorService.BatteryScanProfile = AqlCollectorService.BatteryScanProfile.BALANCED,
            hasBoundUiClients: Boolean = false,
            msSinceLastUiUnbind: Long = 20_000L,
            isConfirmedPassiveBroadcast: Boolean = true,
            isLocationActive: Boolean = false
        ): Long = AqlCollectorService.chooseBleScanReportDelayMs(
            isOffloadedBatchingSupported = isOffloadedBatchingSupported,
            strictFdcdFilterEnabled = strictFdcdFilterEnabled,
            collectorState = collectorState,
            hasActiveGattOrOta = hasActiveGattOrOta,
            needsActiveUnprovisionedGattDiscovery = needsActiveUnprovisionedGattDiscovery,
            isRecentCompanionWake = isRecentCompanionWake,
            isExternalPowerConnected = isExternalPowerConnected,
            batteryScanProfile = batteryScanProfile,
            hasBoundUiClients = hasBoundUiClients,
            msSinceLastUiUnbind = msSinceLastUiUnbind,
            isConfirmedPassiveBroadcast = isConfirmedPassiveBroadcast,
            isLocationActive = isLocationActive
        )

        // BALANCED stays at 10s regardless of location state; BATTERY_SAVER uses 60s when GPS is off
        // and falls back to 10s when active GPS is already waking the AP.
        assertEquals(
            AqlCollectorService.BACKGROUND_BLE_BATCH_REPORT_DELAY_MS,
            delayFor(batteryScanProfile = AqlCollectorService.BatteryScanProfile.BALANCED, isLocationActive = false)
        )
        assertEquals(
            AqlCollectorService.BACKGROUND_BLE_BATCH_REPORT_DELAY_MS,
            delayFor(batteryScanProfile = AqlCollectorService.BatteryScanProfile.BALANCED, isLocationActive = true)
        )
        assertEquals(
            AqlCollectorService.BATTERY_SAVER_BLE_BATCH_REPORT_DELAY_MS,
            delayFor(batteryScanProfile = AqlCollectorService.BatteryScanProfile.BATTERY_SAVER, isLocationActive = false)
        )
        assertEquals(
            AqlCollectorService.BATTERY_SAVER_BLE_BATCH_REPORT_DELAY_MS,
            delayFor(
                collectorState = CollectorState.FIELD_EXCURSION_ACTIVE,
                batteryScanProfile = AqlCollectorService.BatteryScanProfile.BATTERY_SAVER,
                isLocationActive = false
            )
        )
        assertEquals(
            AqlCollectorService.BACKGROUND_BLE_BATCH_REPORT_DELAY_MS,
            delayFor(
                collectorState = CollectorState.FIELD_EXCURSION_ACTIVE,
                batteryScanProfile = AqlCollectorService.BatteryScanProfile.BATTERY_SAVER,
                isLocationActive = true
            )
        )

        // Disabled under any disqualifying condition
        assertEquals(0L, delayFor(batteryScanProfile = AqlCollectorService.BatteryScanProfile.MAX_SAMPLES))
        assertEquals(0L, delayFor(isOffloadedBatchingSupported = false))
        assertEquals(0L, delayFor(strictFdcdFilterEnabled = false))
        assertEquals(0L, delayFor(hasActiveGattOrOta = true))
        assertEquals(0L, delayFor(needsActiveUnprovisionedGattDiscovery = true))
        assertEquals(0L, delayFor(isRecentCompanionWake = true))
        assertEquals(0L, delayFor(isExternalPowerConnected = true))
        assertEquals(0L, delayFor(hasBoundUiClients = true))
        assertEquals(0L, delayFor(msSinceLastUiUnbind = 14_999L))
        assertEquals(0L, delayFor(collectorState = CollectorState.IDLE_OUT_OF_RANGE))
        assertEquals(0L, delayFor(isConfirmedPassiveBroadcast = false))

        // Timestamp reconstruction from elapsedRealtimeNanos
        assertEquals(
            993_000L,
            AqlCollectorService.reconstructBatchPacketWallTimeMs(
                batchReceivedWallMs = 1_000_000L,
                nowElapsedNanos = 50_000_000_000L,
                resultTimestampNanos = 43_000_000_000L
            )
        )
        // Clamps future timestamps to batchReceivedWallMs, preserves 3m Deep Doze deferrals,
        // and clamps stale > 10m timestamps to -600s.
        assertEquals(
            1_000_000L,
            AqlCollectorService.reconstructBatchPacketWallTimeMs(
                batchReceivedWallMs = 1_000_000L,
                nowElapsedNanos = 50_000_000_000L,
                resultTimestampNanos = 52_000_000_000L
            )
        )
        assertEquals(
            820_000L,
            AqlCollectorService.reconstructBatchPacketWallTimeMs(
                batchReceivedWallMs = 1_000_000L,
                nowElapsedNanos = 200_000_000_000L,
                resultTimestampNanos = 20_000_000_000L
            )
        )
        assertEquals(
            400_000L,
            AqlCollectorService.reconstructBatchPacketWallTimeMs(
                batchReceivedWallMs = 1_000_000L,
                nowElapsedNanos = 720_000_000_000L,
                resultTimestampNanos = 20_000_000_000L
            )
        )

        // Non-destructive stale-batch flushing gates on active batching, staleness, and rate limit.
        assertFalse(
            AqlCollectorService.shouldFlushPendingBatchResults(
                isScanning = true,
                activeReportDelayMs = 0L,
                msSinceAnyResult = 60_000L,
                msSinceLastFlush = 60_000L
            )
        )
        assertFalse(
            AqlCollectorService.shouldFlushPendingBatchResults(
                isScanning = false,
                activeReportDelayMs = 10_000L,
                msSinceAnyResult = 60_000L,
                msSinceLastFlush = 60_000L
            )
        )
        assertFalse(
            AqlCollectorService.shouldFlushPendingBatchResults(
                isScanning = true,
                activeReportDelayMs = 10_000L,
                msSinceAnyResult = 44_999L,
                msSinceLastFlush = 60_000L
            )
        )
        assertFalse(
            AqlCollectorService.shouldFlushPendingBatchResults(
                isScanning = true,
                activeReportDelayMs = 10_000L,
                msSinceAnyResult = 45_000L,
                msSinceLastFlush = 29_999L
            )
        )
        assertTrue(
            AqlCollectorService.shouldFlushPendingBatchResults(
                isScanning = true,
                activeReportDelayMs = 10_000L,
                msSinceAnyResult = 45_000L,
                msSinceLastFlush = 30_000L
            )
        )
        // Stale-batch flush threshold scales with longer Battery Saver report delay (60s -> 90s).
        assertFalse(
            AqlCollectorService.shouldFlushPendingBatchResults(
                isScanning = true,
                activeReportDelayMs = 60_000L,
                msSinceAnyResult = 89_999L,
                msSinceLastFlush = 60_000L
            )
        )
        assertTrue(
            AqlCollectorService.shouldFlushPendingBatchResults(
                isScanning = true,
                activeReportDelayMs = 60_000L,
                msSinceAnyResult = 90_000L,
                msSinceLastFlush = 60_000L
            )
        )
        // BLE freshness grace prevents a 60s Battery Saver batch window from flapping to IDLE_OUT_OF_RANGE.
        val sm = ExcursionStateMachine(gpsPauseTimeoutSec = 90L)
        sm.onBleAdvertisement(
            timestampEpochSec = 100L,
            connectedKnownPlaceId = 1,
            hasConfiguredKnownPlaces = true
        )
        assertEquals(
            CollectorState.STATIONARY_KNOWN_AP,
            sm.onTimerTick(220L, bleFreshnessGraceSec = 60L).currentState
        )
        assertEquals(
            CollectorState.IDLE_OUT_OF_RANGE,
            sm.onTimerTick(251L, bleFreshnessGraceSec = 60L).currentState
        )
    }

    @Test
    fun tripSensorBatchingAndDynamicWatchdogCadenceAdaptToContext() {
        // Step sensor FIFO batching
        assertEquals(
            0,
            AqlCollectorService.chooseStepSensorReportLatencyUs(
                hasBoundUiClients = true,
                sensorFifoMaxEventCount = 64
            )
        )
        assertEquals(
            0,
            AqlCollectorService.chooseStepSensorReportLatencyUs(
                hasBoundUiClients = false,
                sensorFifoMaxEventCount = 0
            )
        )
        assertEquals(
            AqlCollectorService.STEP_SENSOR_BACKGROUND_BATCH_LATENCY_US,
            AqlCollectorService.chooseStepSensorReportLatencyUs(
                hasBoundUiClients = false,
                sensorFifoMaxEventCount = 64
            )
        )

        // GNSS request interval & maxUpdateDelayMs
        assertEquals(
            AqlCollectorService.GPS_ACTIVE_INTERVAL_MS to 0L,
            AqlCollectorService.chooseGpsRequestParams(
                hasBoundUiClients = true,
                isStationaryIndoors = true
            )
        )
        assertEquals(
            AqlCollectorService.GPS_ACTIVE_INTERVAL_MS to AqlCollectorService.GPS_BACKGROUND_MAX_UPDATE_DELAY_MS,
            AqlCollectorService.chooseGpsRequestParams(
                hasBoundUiClients = false,
                isStationaryIndoors = false
            )
        )
        assertEquals(
            AqlCollectorService.GPS_STATIONARY_BACKOFF_INTERVAL_MS to AqlCollectorService.GPS_BACKGROUND_MAX_UPDATE_DELAY_MS,
            AqlCollectorService.chooseGpsRequestParams(
                hasBoundUiClients = false,
                isStationaryIndoors = true
            )
        )

        // Dynamic watchdog cadence
        assertEquals(
            AqlCollectorService.WATCHDOG_STATIONARY_BG_INTERVAL_MS,
            AqlCollectorService.computeNextWatchdogDelayMs(
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                hasBoundUiClients = false,
                isPendingWifiLossDebounce = false,
                hasPendingBlipCleanup = false,
                hasActiveGattOrOta = false,
                isRecentCompanionWake = false,
                isPendingPostUnbindTransition = false
            )
        )
        for (nonStationary in listOf(
            CollectorState.IDLE_OUT_OF_RANGE,
            CollectorState.FIELD_EXCURSION_ACTIVE,
            CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED
        )) {
            assertEquals(
                AqlCollectorService.WATCHDOG_ACTIVE_BG_INTERVAL_MS,
                AqlCollectorService.computeNextWatchdogDelayMs(
                    collectorState = nonStationary,
                    hasBoundUiClients = false,
                    isPendingWifiLossDebounce = false,
                    hasPendingBlipCleanup = false,
                    hasActiveGattOrOta = false,
                    isRecentCompanionWake = false,
                    isPendingPostUnbindTransition = false
                )
            )
        }
        // Any fast-timer or UI condition keeps watchdog at 5s
        assertEquals(
            AqlCollectorService.WATCHDOG_FAST_INTERVAL_MS,
            AqlCollectorService.computeNextWatchdogDelayMs(
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                hasBoundUiClients = true,
                isPendingWifiLossDebounce = false,
                hasPendingBlipCleanup = false,
                hasActiveGattOrOta = false,
                isRecentCompanionWake = false,
                isPendingPostUnbindTransition = false
            )
        )
        assertEquals(
            AqlCollectorService.WATCHDOG_FAST_INTERVAL_MS,
            AqlCollectorService.computeNextWatchdogDelayMs(
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                hasBoundUiClients = false,
                isPendingWifiLossDebounce = true,
                hasPendingBlipCleanup = false,
                hasActiveGattOrOta = false,
                isRecentCompanionWake = false,
                isPendingPostUnbindTransition = false
            )
        )
        assertEquals(
            AqlCollectorService.WATCHDOG_FAST_INTERVAL_MS,
            AqlCollectorService.computeNextWatchdogDelayMs(
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                hasBoundUiClients = false,
                isPendingWifiLossDebounce = false,
                hasPendingBlipCleanup = true,
                hasActiveGattOrOta = false,
                isRecentCompanionWake = false,
                isPendingPostUnbindTransition = false
            )
        )
        assertEquals(
            AqlCollectorService.WATCHDOG_FAST_INTERVAL_MS,
            AqlCollectorService.computeNextWatchdogDelayMs(
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                hasBoundUiClients = false,
                isPendingWifiLossDebounce = false,
                hasPendingBlipCleanup = false,
                hasActiveGattOrOta = true,
                isRecentCompanionWake = false,
                isPendingPostUnbindTransition = false
            )
        )
        assertEquals(
            AqlCollectorService.WATCHDOG_FAST_INTERVAL_MS,
            AqlCollectorService.computeNextWatchdogDelayMs(
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                hasBoundUiClients = false,
                isPendingWifiLossDebounce = false,
                hasPendingBlipCleanup = false,
                hasActiveGattOrOta = false,
                isRecentCompanionWake = true,
                isPendingPostUnbindTransition = false
            )
        )
        assertEquals(
            AqlCollectorService.WATCHDOG_FAST_INTERVAL_MS,
            AqlCollectorService.computeNextWatchdogDelayMs(
                collectorState = CollectorState.STATIONARY_KNOWN_AP,
                hasBoundUiClients = false,
                isPendingWifiLossDebounce = false,
                hasPendingBlipCleanup = false,
                hasActiveGattOrOta = false,
                isRecentCompanionWake = false,
                isPendingPostUnbindTransition = true
            )
        )
    }

    @Test
    fun bleIdentifierModesIsolateRealAndTestIdentifiersAcrossRuntimeHelpers() {
        assertEquals(
            BleIdentifierMode.REAL_ONLY,
            BleIdentifierMode.fromBuildFlags(acceptRealBeacons = true, acceptTestBeacons = false)
        )
        assertEquals(
            BleIdentifierMode.REAL_ONLY,
            BleIdentifierMode.fromBuildFlags(acceptRealBeacons = false, acceptTestBeacons = false)
        )
        assertEquals(
            BleIdentifierMode.TEST_ONLY,
            BleIdentifierMode.fromBuildFlags(acceptRealBeacons = false, acceptTestBeacons = true)
        )
        assertEquals(
            BleIdentifierMode.REAL_AND_TEST,
            BleIdentifierMode.fromBuildFlags(acceptRealBeacons = true, acceptTestBeacons = true)
        )
        // Debug unit-test builds accept both real and test identifiers.
        assertEquals(BleIdentifierMode.REAL_AND_TEST, AqlCollectorService.currentBleIdentifierMode())

        val realIds = setOf(
            QingpingBleParser.QINGPING_SERVICE_UUID_STRING,
            QingpingBleParser.BTHOME_V2_SERVICE_UUID_STRING,
            AqlCollectorService.XIAOMI_MIBEACON_SERVICE_UUID_STRING
        )
        val testIds = setOf(
            QingpingBleParser.TEST_QINGPING_SERVICE_UUID_STRING,
            QingpingBleParser.TEST_BTHOME_V2_SERVICE_UUID_STRING,
            QingpingBleParser.TEST_MIBEACON_SERVICE_UUID_STRING
        )

        // Scan filter specs preserve exact 1:1 filter counts between REAL_ONLY and TEST_ONLY.
        for (includeFe95 in listOf(false, true)) {
            val realSpec = BleScanController.buildScanFilterSpec(BleIdentifierMode.REAL_ONLY, includeFe95)
            val testSpec = BleScanController.buildScanFilterSpec(BleIdentifierMode.TEST_ONLY, includeFe95)
            val bothSpec = BleScanController.buildScanFilterSpec(BleIdentifierMode.REAL_AND_TEST, includeFe95)

            assertEquals(realSpec.serviceDataUuids.size, testSpec.serviceDataUuids.size)
            assertEquals(realSpec.deviceNames.size, testSpec.deviceNames.size)

            assertTrue(realSpec.serviceDataUuids.contains(QingpingBleParser.QINGPING_SERVICE_UUID_STRING))
            assertTrue(realSpec.serviceDataUuids.contains(QingpingBleParser.BTHOME_V2_SERVICE_UUID_STRING))
            assertEquals(includeFe95, realSpec.serviceDataUuids.contains(AqlCollectorService.XIAOMI_MIBEACON_SERVICE_UUID_STRING))
            assertTrue(realSpec.serviceDataUuids.none { it in testIds })
            assertEquals(listOf(AqlCollectorService.QINGPING_AIR_MONITOR_LITE_NAME), realSpec.deviceNames)

            assertTrue(testSpec.serviceDataUuids.contains(QingpingBleParser.TEST_QINGPING_SERVICE_UUID_STRING))
            assertTrue(testSpec.serviceDataUuids.contains(QingpingBleParser.TEST_BTHOME_V2_SERVICE_UUID_STRING))
            assertEquals(includeFe95, testSpec.serviceDataUuids.contains(QingpingBleParser.TEST_MIBEACON_SERVICE_UUID_STRING))
            assertTrue(testSpec.serviceDataUuids.none { it in realIds })
            assertEquals(listOf(QingpingBleParser.TEST_MONITOR_DEVICE_NAME), testSpec.deviceNames)

            assertTrue(bothSpec.serviceDataUuids.containsAll(realSpec.serviceDataUuids))
            assertTrue(bothSpec.serviceDataUuids.containsAll(testSpec.serviceDataUuids))
            assertTrue(bothSpec.deviceNames.containsAll(realSpec.deviceNames))
            assertTrue(bothSpec.deviceNames.containsAll(testSpec.deviceNames))
        }

        // Runtime telemetry & MiBeacon payload extraction honors each mode strictly.
        val qingpingPayload = QingpingBleParser.fromHexString("88 24 BA AB 12 34 2D 58 01 04 E1 00 B0 01 12 04 0C 00 13 00 13 02 79 04")
        val btHomePayload = QingpingBleParser.fromHexString("40 00 2A 01 5E 02 CA 08 03 E0 10 0D 0C 00 0E 13 00 12 79 04")
        val fe95Payload = QingpingBleParser.fromHexString("30 58 3D 0C 43 BC AB 12 34 2D 58 1D BA AB")

        val realOnlyQp = mapOf(QingpingBleParser.QINGPING_SERVICE_UUID_STRING to qingpingPayload)
        val realOnlyBt = mapOf(QingpingBleParser.BTHOME_V2_SERVICE_UUID_STRING to btHomePayload)
        val realOnlyFe95 = mapOf(AqlCollectorService.XIAOMI_MIBEACON_SERVICE_UUID_STRING to fe95Payload)
        val testOnlyQp = mapOf(QingpingBleParser.TEST_QINGPING_SERVICE_UUID_STRING to qingpingPayload)
        val testOnlyBt = mapOf(QingpingBleParser.TEST_BTHOME_V2_SERVICE_UUID_STRING to btHomePayload)
        val testOnlyFe95 = mapOf(QingpingBleParser.TEST_MIBEACON_SERVICE_UUID_STRING to fe95Payload)

        // REAL_ONLY accepts real, rejects test.
        assertEquals(1145, QingpingBleParser.parseServiceData(BleScanController.extractTelemetryServiceDataPayloads(BleIdentifierMode.REAL_ONLY) { realOnlyQp[it] }.first!!)?.co2Ppm)
        assertEquals(1145, QingpingBleParser.parseBtHomeV2ServiceData(BleScanController.extractTelemetryServiceDataPayloads(BleIdentifierMode.REAL_ONLY) { realOnlyBt[it] }.second!!)?.co2Ppm)
        assertTrue(BleScanController.extractMiBeaconServiceData(BleIdentifierMode.REAL_ONLY) { realOnlyFe95[it] } != null)
        assertEquals(null to null, BleScanController.extractTelemetryServiceDataPayloads(BleIdentifierMode.REAL_ONLY) { testOnlyQp[it] })
        assertEquals(null to null, BleScanController.extractTelemetryServiceDataPayloads(BleIdentifierMode.REAL_ONLY) { testOnlyBt[it] })
        assertNull(BleScanController.extractMiBeaconServiceData(BleIdentifierMode.REAL_ONLY) { testOnlyFe95[it] })

        // TEST_ONLY accepts test, rejects real.
        assertEquals(1145, QingpingBleParser.parseServiceData(BleScanController.extractTelemetryServiceDataPayloads(BleIdentifierMode.TEST_ONLY) { testOnlyQp[it] }.first!!)?.co2Ppm)
        assertEquals(1145, QingpingBleParser.parseBtHomeV2ServiceData(BleScanController.extractTelemetryServiceDataPayloads(BleIdentifierMode.TEST_ONLY) { testOnlyBt[it] }.second!!)?.co2Ppm)
        assertTrue(BleScanController.extractMiBeaconServiceData(BleIdentifierMode.TEST_ONLY) { testOnlyFe95[it] } != null)
        assertEquals(null to null, BleScanController.extractTelemetryServiceDataPayloads(BleIdentifierMode.TEST_ONLY) { realOnlyQp[it] })
        assertEquals(null to null, BleScanController.extractTelemetryServiceDataPayloads(BleIdentifierMode.TEST_ONLY) { realOnlyBt[it] })
        assertNull(BleScanController.extractMiBeaconServiceData(BleIdentifierMode.TEST_ONLY) { realOnlyFe95[it] })

        // REAL_AND_TEST accepts both.
        assertEquals(1145, QingpingBleParser.parseServiceData(BleScanController.extractTelemetryServiceDataPayloads(BleIdentifierMode.REAL_AND_TEST) { realOnlyQp[it] }.first!!)?.co2Ppm)
        assertEquals(1145, QingpingBleParser.parseServiceData(BleScanController.extractTelemetryServiceDataPayloads(BleIdentifierMode.REAL_AND_TEST) { testOnlyQp[it] }.first!!)?.co2Ppm)
        assertEquals(1145, QingpingBleParser.parseBtHomeV2ServiceData(BleScanController.extractTelemetryServiceDataPayloads(BleIdentifierMode.REAL_AND_TEST) { realOnlyBt[it] }.second!!)?.co2Ppm)
        assertEquals(1145, QingpingBleParser.parseBtHomeV2ServiceData(BleScanController.extractTelemetryServiceDataPayloads(BleIdentifierMode.REAL_AND_TEST) { testOnlyBt[it] }.second!!)?.co2Ppm)
        assertTrue(BleScanController.extractMiBeaconServiceData(BleIdentifierMode.REAL_AND_TEST) { realOnlyFe95[it] } != null)
        assertTrue(BleScanController.extractMiBeaconServiceData(BleIdentifierMode.REAL_AND_TEST) { testOnlyFe95[it] } != null)

        // Companion association filters preserve bidirectional isolation and 1:1 count parity.
        val realAssoc = CompanionDeviceHelper.associationFilterServiceUuidStrings(BleIdentifierMode.REAL_ONLY)
        val testAssoc = CompanionDeviceHelper.associationFilterServiceUuidStrings(BleIdentifierMode.TEST_ONLY)
        val bothAssoc = CompanionDeviceHelper.associationFilterServiceUuidStrings(BleIdentifierMode.REAL_AND_TEST)
        assertEquals(realAssoc.size, testAssoc.size)
        assertTrue(realAssoc.containsAll(realIds) && realAssoc.none { it in testIds })
        assertTrue(testAssoc.containsAll(testIds) && testAssoc.none { it in realIds })
        assertTrue(bothAssoc.containsAll(realIds) && bothAssoc.containsAll(testIds))

        val realNames = CompanionDeviceHelper.associationFilterNamePatternStrings(BleIdentifierMode.REAL_ONLY)
        val testNames = CompanionDeviceHelper.associationFilterNamePatternStrings(BleIdentifierMode.TEST_ONLY)
        val bothNames = CompanionDeviceHelper.associationFilterNamePatternStrings(BleIdentifierMode.REAL_AND_TEST)
        assertEquals(realNames.size, testNames.size)
        assertTrue(realNames.all { it.contains("Qingping") } && realNames.none { it.contains("AirSlice") })
        assertTrue(testNames.all { it.contains("AirSlice TestMonitor") } && testNames.none { it.contains("Qingping") })
        assertEquals(2, bothNames.size)

        // telemetryScanServiceUuidStrings helper delegates match the build spec.
        assertEquals(
            listOf(QingpingBleParser.QINGPING_SERVICE_UUID_STRING, QingpingBleParser.BTHOME_V2_SERVICE_UUID_STRING),
            AqlCollectorService.telemetryScanServiceUuidStrings(BleIdentifierMode.REAL_ONLY)
        )
        assertEquals(
            listOf(QingpingBleParser.TEST_QINGPING_SERVICE_UUID_STRING, QingpingBleParser.TEST_BTHOME_V2_SERVICE_UUID_STRING),
            AqlCollectorService.telemetryScanServiceUuidStrings(BleIdentifierMode.TEST_ONLY)
        )
    }
}
