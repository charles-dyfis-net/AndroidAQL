package io.github.androidaql.service

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.androidaql.ble.BleIdentifierMode
import io.github.androidaql.ble.QingpingBleParser
import io.github.androidaql.engine.ExcursionStateMachine
import io.github.androidaql.util.HardwareDiagnosticLogger
import java.util.Locale

/**
 * Manages adaptive BLE scanning (LOW_POWER / BALANCED / LOW_LATENCY + offloaded scan batching),
 * hardware scan filters for Qingping `0xFDCD` / BTHome v2 `0xFCD2` / optional `0xFE95`,
 * zero-HashMap service-data extraction, and single-pass batch deduplication.
 */
internal class BleScanController(
    private val context: Context,
    private val mainHandler: Handler,
    private val identifierMode: BleIdentifierMode,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        val hwLogger: HardwareDiagnosticLogger
        val stateMachine: ExcursionStateMachine
        val devConfig: AqlCollectorService.DevKeepAliveConfig
        fun isSleepingForAbsentCompanion(): Boolean
        fun isExternalPowerConnected(): Boolean
        fun getBatteryScanProfile(): AqlCollectorService.BatteryScanProfile
        fun hasBoundUiClients(): Boolean
        fun getLastUiUnbindMs(): Long
        fun getLastCompanionAppearedMs(): Long
        fun isDeveloperModeEnabled(): Boolean
        fun isConfirmedPassiveBroadcast(): Boolean
        fun isLocationActive(): Boolean
        fun hasActiveGattSession(): Boolean
        fun hasActiveGattOrPendingOps(): Boolean
        fun needsActiveUnprovisionedGattDiscovery(): Boolean
        fun onRealBleHeard(nowMs: Long)
        fun onNonFdcdQingpingHeard(device: BluetoothDevice, nowMs: Long)
        fun onFdcdUnprovisionedHeard(device: BluetoothDevice?, packetTimestampMs: Long, nowMs: Long)
        fun onDecodedFrameFromScan(
            decoded: QingpingBleParser.DecodedQingpingFrame,
            overTheAirBleAddress: String?,
            advertisedDeviceName: String?
        )
        fun appendRawFrameLog(entry: String)
        fun notifyListeners()
    }

    internal enum class ScanResyncAction {
        NO_CHANGE,
        SKIP_MIN_INTERVAL,
        DEFER_FOR_THROTTLE,
        RESTART_NOW
    }

    internal enum class ScanConfirmState {
        IDLE,
        PENDING_PROBE,
        AWAITING_PROBE_ANSWER,
        CONFIRMED
    }

    internal enum class ScanFailedAction {
        IGNORE_STOPPED,
        CONFIRM_RUNNING,
        TREAT_AS_FAILURE
    }

    private data class ScanDecisionContext(
        val collectorState: ExcursionStateMachine.CollectorState,
        val hasActiveGattSession: Boolean,
        val hasActiveGattOrPendingOps: Boolean,
        val needsActiveUnprovisionedGattDiscovery: Boolean,
        val isRecentCompanionWake: Boolean,
        val isExternalPowerConnected: Boolean,
        val batteryScanProfile: AqlCollectorService.BatteryScanProfile,
        val hasBoundUiClients: Boolean,
        val msSinceLastUiUnbind: Long,
        val isConfirmedPassiveBroadcast: Boolean,
        val isLocationActive: Boolean
    )

    private var bluetoothAdapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private var bleScanner: BluetoothLeScanner? = bluetoothAdapter?.bluetoothLeScanner

    var isScanning: Boolean = false
        private set
    private var activeScanMode: Int = -1
    private var activeIncludeFe95Filter: Boolean = true
    private var activeStrictFdcdFilter: Boolean = true
    var activeScanReportDelayMs: Long = 0L
        private set
    private var lastScanStartMs: Long = 0L

    @Volatile
    private var lastAnyScanResultMs: Long = 0L
    private var lastBatchFlushMs: Long = 0L

    var strictFdcdFilterEnabled: Boolean = true
        private set

    var lastSeenBleDevice: BluetoothDevice? = null
        private set
    private var lastFdcdBleDevice: BluetoothDevice? = null
    private var lastConnectableQingpingDevice: BluetoothDevice? = null
    private val lastFe95FrameCntByMac = HashMap<String, Int>()
    private val lastNonFdcdLogMsByMac = HashMap<String, Long>()
    private val recentScanStartElapsedMs = ArrayDeque<Long>()
    private var pendingDeferredStartRunnable: Runnable? = null
    private var pendingDeferredResyncRunnable: Runnable? = null
    private var pendingFailureRetryRunnable: Runnable? = null
    private var pendingConfirmProbeRunnable: Runnable? = null
    private var pendingConfirmTimeoutRunnable: Runnable? = null
    private var activeScanFilters: List<ScanFilter> = emptyList()
    private var activeScanSettings: ScanSettings? = null
    private var activeScanStartElapsedMs: Long? = null
    @Volatile
    private var scanConfirmState: ScanConfirmState = ScanConfirmState.IDLE

    private fun cancelDeferredStart() {
        pendingDeferredStartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingDeferredStartRunnable = null
    }

    private fun cancelDeferredResync() {
        pendingDeferredResyncRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingDeferredResyncRunnable = null
    }

    private fun cancelFailureRetry() {
        pendingFailureRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingFailureRetryRunnable = null
    }

    private fun cancelConfirmCheck() {
        pendingConfirmProbeRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingConfirmProbeRunnable = null
        pendingConfirmTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingConfirmTimeoutRunnable = null
    }

    private fun cancelAllPendingRunnables() {
        cancelDeferredStart()
        cancelDeferredResync()
        cancelFailureRetry()
        cancelConfirmCheck()
    }

    private fun markScanConfirmedRunning() {
        if (scanConfirmState != ScanConfirmState.CONFIRMED) {
            scanConfirmState = ScanConfirmState.CONFIRMED
            cancelConfirmCheck()
            callbacks.hwLogger.logEvent(
                "BLE_SCAN_CONFIRMED",
                mapOf(
                    "scan_mode" to activeScanMode,
                    "report_delay_ms" to activeScanReportDelayMs
                )
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun scheduleScanConfirmProbe() {
        cancelConfirmCheck()
        scanConfirmState = ScanConfirmState.PENDING_PROBE
        val probeRunnable = Runnable {
            pendingConfirmProbeRunnable = null
            if (!isScanning || scanConfirmState != ScanConfirmState.PENDING_PROBE ||
                callbacks.isSleepingForAbsentCompanion()
            ) {
                return@Runnable
            }
            val scanner = bleScanner ?: return@Runnable
            val settings = activeScanSettings ?: return@Runnable
            val filters = activeScanFilters
            scanConfirmState = ScanConfirmState.AWAITING_PROBE_ANSWER
            val timeoutRunnable = Runnable {
                pendingConfirmTimeoutRunnable = null
                if (!isScanning || scanConfirmState != ScanConfirmState.AWAITING_PROBE_ANSWER) {
                    return@Runnable
                }
                // No ALREADY_STARTED answer arrived: the initial start was silently refused.
                // Refused starts do not consume Android's 5-in-30s limit, so drop the refused
                // start from local history (without recording the probe) and retry after 10 s.
                removeRefusedScanStart(recentScanStartElapsedMs, activeScanStartElapsedMs)
                activeScanStartElapsedMs = null
                callbacks.hwLogger.logEvent(
                    "BLE_SCAN_REFUSED",
                    mapOf(
                        "scan_mode" to activeScanMode,
                        "report_delay_ms" to activeScanReportDelayMs,
                        "recent_starts" to recentScanStartElapsedMs.size,
                        "retry_delay_ms" to SCAN_REFUSED_RETRY_DELAY_MS
                    )
                )
                stopBleScan(force = true)
                if (!callbacks.isSleepingForAbsentCompanion()) {
                    val retryRunnable = Runnable {
                        pendingDeferredStartRunnable = null
                        if (!callbacks.isSleepingForAbsentCompanion()) {
                            startBleScan()
                        }
                    }
                    pendingDeferredStartRunnable = retryRunnable
                    mainHandler.postDelayed(retryRunnable, SCAN_REFUSED_RETRY_DELAY_MS)
                }
            }
            pendingConfirmTimeoutRunnable = timeoutRunnable
            mainHandler.postDelayed(timeoutRunnable, SCAN_CONFIRM_ANSWER_TIMEOUT_MS)
            runCatching { scanner.startScan(filters, settings, bleScanCallback) }
        }
        pendingConfirmProbeRunnable = probeRunnable
        mainHandler.postDelayed(probeRunnable, SCAN_CONFIRM_CHECK_DELAY_MS)
    }

    private fun computeScanContext(nowMs: Long = System.currentTimeMillis()): ScanDecisionContext {
        val lastCompMs = callbacks.getLastCompanionAppearedMs()
        val lastUnbindMs = callbacks.getLastUiUnbindMs()
        val msSinceLastUiUnbind = if (lastUnbindMs > 0L) {
            (nowMs - lastUnbindMs).coerceAtLeast(0L)
        } else {
            AqlCollectorService.BLE_BATCH_POST_UNBIND_GRACE_MS
        }
        return ScanDecisionContext(
            collectorState = callbacks.stateMachine.currentState,
            hasActiveGattSession = callbacks.hasActiveGattSession(),
            hasActiveGattOrPendingOps = callbacks.hasActiveGattOrPendingOps(),
            needsActiveUnprovisionedGattDiscovery = callbacks.needsActiveUnprovisionedGattDiscovery(),
            isRecentCompanionWake = lastCompMs > 0L && (nowMs - lastCompMs) < AqlCollectorService.COMPANION_WAKE_BOOST_WINDOW_MS,
            isExternalPowerConnected = callbacks.isExternalPowerConnected(),
            batteryScanProfile = callbacks.getBatteryScanProfile(),
            hasBoundUiClients = callbacks.hasBoundUiClients(),
            msSinceLastUiUnbind = msSinceLastUiUnbind,
            isConfirmedPassiveBroadcast = callbacks.isConfirmedPassiveBroadcast(),
            isLocationActive = callbacks.isLocationActive()
        )
    }

    private fun computeDesiredBleScanMode(ctx: ScanDecisionContext): Int =
        chooseBleScanMode(
            strictFdcdFilterEnabled = strictFdcdFilterEnabled,
            collectorState = ctx.collectorState,
            hasActiveGattOrOta = ctx.hasActiveGattSession,
            needsActiveUnprovisionedGattDiscovery = ctx.needsActiveUnprovisionedGattDiscovery,
            isRecentCompanionWake = ctx.isRecentCompanionWake,
            isExternalPowerConnected = ctx.isExternalPowerConnected,
            batteryScanProfile = ctx.batteryScanProfile,
            hasBoundUiClients = ctx.hasBoundUiClients
        )

    private fun computeDesiredIncludeFe95Filter(ctx: ScanDecisionContext): Boolean =
        shouldIncludeFe95ScanFilter(
            hasActiveGattOrOta = ctx.hasActiveGattOrPendingOps,
            collectorState = ctx.collectorState,
            keepAliveStrategy = callbacks.devConfig.strategy,
            isConfirmedPassiveBroadcast = ctx.isConfirmedPassiveBroadcast
        )

    private fun computeDesiredBleScanReportDelayMs(ctx: ScanDecisionContext): Long =
        chooseBleScanReportDelayMs(
            isOffloadedBatchingSupported = bluetoothAdapter?.isOffloadedScanBatchingSupported == true,
            strictFdcdFilterEnabled = strictFdcdFilterEnabled,
            collectorState = ctx.collectorState,
            hasActiveGattOrOta = ctx.hasActiveGattOrPendingOps,
            needsActiveUnprovisionedGattDiscovery = ctx.needsActiveUnprovisionedGattDiscovery,
            isRecentCompanionWake = ctx.isRecentCompanionWake,
            isExternalPowerConnected = ctx.isExternalPowerConnected,
            batteryScanProfile = ctx.batteryScanProfile,
            hasBoundUiClients = ctx.hasBoundUiClients,
            msSinceLastUiUnbind = ctx.msSinceLastUiUnbind,
            isConfirmedPassiveBroadcast = ctx.isConfirmedPassiveBroadcast,
            isLocationActive = ctx.isLocationActive
        )

    /**
     * Resolves the connectable `:BC` BluetoothDevice for GATT operations.
     * Note: While the 6-byte device ID embedded inside the `0xFDCD` payload is the base Wi-Fi MAC (`:BA`),
     * the actual BLE radio address (`result.device.address`) for both `0xFDCD` and `0xFE95` advertisements
     * is already `:BC` (`MAC + 2`). Never add +2 to `result.device.address`, or `:BC` becomes `:BE`.
     */
    fun resolveConnectableQingpingDevice(): BluetoothDevice? {
        lastConnectableQingpingDevice?.let { return it }
        lastFdcdBleDevice?.let {
            lastConnectableQingpingDevice = it
            return it
        }
        return lastSeenBleDevice
    }

    fun setStrictFdcdScanFilter(strict: Boolean) {
        if (strictFdcdFilterEnabled != strict) {
            strictFdcdFilterEnabled = strict
            if (isScanning) {
                syncBleScanModeIfNeeded(force = true)
            }
            callbacks.notifyListeners()
        }
    }

    /**
     * OR'ed hardware scan filters derived from [buildScanFilterSpec] according to [identifierMode]:
     * - `REAL_ONLY` (`release`): `0xFDCD`, `0xFCD2`, optional `0xFE95`, and `"Qingping Air Monitor Lite"`.
     * - `TEST_ONLY` (`benchmark`): `0xA050`, `0xA051`, optional `0xA095`, and `"AirSlice TestMonitor"`.
     * - `REAL_AND_TEST` (`debug`): both real and test identifier sets.
     */
    private fun buildQingpingScanFilters(includeFe95: Boolean): List<ScanFilter> {
        val spec = buildScanFilterSpec(identifierMode, includeFe95)
        val filters = ArrayList<ScanFilter>(spec.serviceDataUuids.size + spec.deviceNames.size + 2)
        for (uuid in spec.serviceDataUuids) {
            filters.add(ScanFilter.Builder().setServiceData(parcelUuidFor(uuid), ByteArray(0)).build())
        }
        for (deviceName in spec.deviceNames) {
            filters.add(ScanFilter.Builder().setDeviceName(deviceName).build())
        }
        // Belt-and-braces: exact-address filters for any CGDN1 MACs already seen this session.
        listOfNotNull(lastSeenBleDevice?.address, lastConnectableQingpingDevice?.address)
            .distinct()
            .forEach { addr -> filters.add(ScanFilter.Builder().setDeviceAddress(addr).build()) }
        return filters
    }

    fun syncBleScanModeIfNeeded(force: Boolean = false) {
        val nowMs = System.currentTimeMillis()
        val ctx = computeScanContext(nowMs)
        val desiredMode = computeDesiredBleScanMode(ctx)
        val desiredIncludeFe95 = computeDesiredIncludeFe95Filter(ctx)
        val desiredReportDelayMs = computeDesiredBleScanReportDelayMs(ctx)
        val configChanged = desiredMode != activeScanMode ||
            desiredIncludeFe95 != activeIncludeFe95Filter ||
            desiredReportDelayMs != activeScanReportDelayMs ||
            strictFdcdFilterEnabled != activeStrictFdcdFilter
        val throttleDelayMs = computeScanStartThrottleDelayMs(
            recentScanStartElapsedMs,
            SystemClock.elapsedRealtime()
        )
        when (
            decideScanResyncAction(
                isScanning = isScanning,
                isSleeping = callbacks.isSleepingForAbsentCompanion(),
                configChanged = configChanged,
                force = force,
                msSinceLastScanStart = nowMs - lastScanStartMs,
                minSwitchIntervalMs = AqlCollectorService.MIN_SCAN_MODE_SWITCH_INTERVAL_MS,
                throttleDelayMs = throttleDelayMs
            )
        ) {
            ScanResyncAction.NO_CHANGE -> {
                cancelDeferredResync()
                return
            }
            ScanResyncAction.SKIP_MIN_INTERVAL -> return
            ScanResyncAction.DEFER_FOR_THROTTLE -> {
                if (pendingDeferredResyncRunnable == null) {
                    callbacks.hwLogger.logEvent(
                        "BLE_SCAN_RESYNC_DEFERRED",
                        mapOf(
                            "delay_ms" to throttleDelayMs,
                            "recent_starts" to recentScanStartElapsedMs.size,
                            "window_ms" to SCAN_START_THROTTLE_WINDOW_MS,
                            "force" to force,
                            "strict_software_filter" to strictFdcdFilterEnabled,
                            "to_mode" to desiredMode,
                            "to_fe95" to desiredIncludeFe95,
                            "to_report_delay_ms" to desiredReportDelayMs
                        )
                    )
                    val runnable = Runnable {
                        pendingDeferredResyncRunnable = null
                        if (isScanning && !callbacks.isSleepingForAbsentCompanion()) {
                            syncBleScanModeIfNeeded(force = true)
                        }
                    }
                    pendingDeferredResyncRunnable = runnable
                    mainHandler.postDelayed(runnable, throttleDelayMs)
                }
                return
            }
            ScanResyncAction.RESTART_NOW -> {
                cancelDeferredResync()
                callbacks.hwLogger.logEvent(
                    "BLE_SCAN_MODE_CHANGED",
                    mapOf(
                        "from_mode" to activeScanMode,
                        "to_mode" to desiredMode,
                        "from_fe95" to activeIncludeFe95Filter,
                        "to_fe95" to desiredIncludeFe95,
                        "from_strict" to activeStrictFdcdFilter,
                        "to_strict" to strictFdcdFilterEnabled,
                        "from_report_delay_ms" to activeScanReportDelayMs,
                        "to_report_delay_ms" to desiredReportDelayMs,
                        "state" to ctx.collectorState.name,
                        "external_power" to ctx.isExternalPowerConnected,
                        "battery_scan_profile" to ctx.batteryScanProfile.id
                    )
                )
                stopBleScan()
                startBleScan()
            }
        }
    }

    /**
     * Guards against the OS silently demoting or starving our scan:
     * - Broad (unfiltered) discovery mode: proactively restart every 4 min.
     * - Idle out-of-range hardware-filtered mode: defer restarts to 15 min so we don't churn BLE every 2 min.
     * - Active monitoring/excursion: if no scan result arrives for 60s, restart (at most every 2 min).
     */
    fun restartScanIfStalled() {
        val nowMs = System.currentTimeMillis()
        val sinceStart = nowMs - lastScanStartMs
        val sinceResult = nowMs - lastAnyScanResultMs
        val restartReason = shouldRestartBleScan(
            isScanning = isScanning,
            strictFdcdFilterEnabled = strictFdcdFilterEnabled,
            collectorState = callbacks.stateMachine.currentState,
            msSinceStart = sinceStart,
            msSinceAnyResult = sinceResult,
            activeReportDelayMs = activeScanReportDelayMs
        ) ?: return
        if (computeScanStartThrottleDelayMs(recentScanStartElapsedMs, SystemClock.elapsedRealtime()) > 0L) {
            return
        }

        callbacks.hwLogger.logEvent(
            "BLE_SCAN_RESTART",
            mapOf(
                "reason" to restartReason,
                "scan_mode" to activeScanMode,
                "ms_since_start" to sinceStart,
                "ms_since_any_result" to sinceResult
            )
        )
        stopBleScan()
        startBleScan()
    }

    @SuppressLint("MissingPermission")
    fun flushPendingBatchIfStale(nowMs: Long = System.currentTimeMillis()): Boolean {
        val msSinceResult = nowMs - lastAnyScanResultMs
        val msSinceFlush = nowMs - lastBatchFlushMs
        if (!shouldFlushPendingBatchResults(
                isScanning = isScanning,
                activeReportDelayMs = activeScanReportDelayMs,
                msSinceAnyResult = msSinceResult,
                msSinceLastFlush = msSinceFlush
            )
        ) {
            return false
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        lastBatchFlushMs = nowMs
        val flushed = runCatching { bleScanner?.flushPendingScanResults(bleScanCallback) }.isSuccess
        callbacks.hwLogger.logEvent(
            "BLE_BATCH_STALE_FLUSH",
            mapOf(
                "flushed" to flushed,
                "report_delay_ms" to activeScanReportDelayMs,
                "ms_since_any_result" to msSinceResult,
                "ms_since_last_flush" to msSinceFlush
            )
        )
        return flushed
    }

    @SuppressLint("MissingPermission")
    fun startBleScan() {
        if (callbacks.isSleepingForAbsentCompanion()) return
        if (!AqlCollectorService.hasBluetoothScanPermission(context)) {
            callbacks.hwLogger.logEvent("BLE_SCAN_PERMISSION_DEFERRED", emptyMap())
            return
        }
        val scanner = bleScanner ?: run {
            bluetoothAdapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            bluetoothAdapter?.bluetoothLeScanner?.also { bleScanner = it }
        }
        if (scanner == null) {
            callbacks.hwLogger.logEvent(
                "BLE_SCAN_UNAVAILABLE",
                mapOf("adapter_enabled" to (bluetoothAdapter?.isEnabled == true))
            )
            return
        }

        if (isScanning) {
            cancelDeferredStart()
            cancelFailureRetry()
            return
        }
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val throttleDelayMs = computeScanStartThrottleDelayMs(recentScanStartElapsedMs, nowElapsedMs)
        if (throttleDelayMs > 0L) {
            if (pendingDeferredStartRunnable == null) {
                callbacks.hwLogger.logEvent(
                    "BLE_SCAN_START_DEFERRED",
                    mapOf(
                        "delay_ms" to throttleDelayMs,
                        "recent_starts" to recentScanStartElapsedMs.size,
                        "window_ms" to SCAN_START_THROTTLE_WINDOW_MS
                    )
                )
                val runnable = Runnable {
                    pendingDeferredStartRunnable = null
                    if (!callbacks.isSleepingForAbsentCompanion()) {
                        startBleScan()
                    }
                }
                pendingDeferredStartRunnable = runnable
                mainHandler.postDelayed(runnable, throttleDelayMs)
            }
            return
        }
        cancelDeferredStart()
        cancelDeferredResync()
        cancelFailureRetry()
        try {
            val ctx = computeScanContext()
            val desiredMode = computeDesiredBleScanMode(ctx)
            val desiredIncludeFe95 = computeDesiredIncludeFe95Filter(ctx)
            val desiredReportDelayMs = computeDesiredBleScanReportDelayMs(ctx)
            val settings = ScanSettings.Builder()
                .setScanMode(desiredMode)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setReportDelay(desiredReportDelayMs)
                .build()
            val filters = if (strictFdcdFilterEnabled) buildQingpingScanFilters(desiredIncludeFe95) else emptyList()
            scanner.startScan(filters, settings, bleScanCallback)
            recentScanStartElapsedMs.addLast(nowElapsedMs)
            activeScanStartElapsedMs = nowElapsedMs
            activeScanFilters = filters
            activeScanSettings = settings
            isScanning = true
            activeScanMode = desiredMode
            activeIncludeFe95Filter = desiredIncludeFe95
            activeStrictFdcdFilter = strictFdcdFilterEnabled
            activeScanReportDelayMs = desiredReportDelayMs
            lastScanStartMs = System.currentTimeMillis()
            lastAnyScanResultMs = lastScanStartMs
            lastBatchFlushMs = lastScanStartMs
            scheduleScanConfirmProbe()
            callbacks.hwLogger.logEvent(
                "BLE_SCAN_STARTED",
                mapOf(
                    "strict_software_filter" to strictFdcdFilterEnabled,
                    "hardware_filter_count" to filters.size,
                    "include_fe95_filter" to desiredIncludeFe95,
                    "scan_mode" to desiredMode,
                    "report_delay_ms" to desiredReportDelayMs,
                    "external_power" to ctx.isExternalPowerConnected,
                    "battery_scan_profile" to ctx.batteryScanProfile.id
                )
            )
        } catch (se: SecurityException) {
            isScanning = false
            activeScanMode = -1
            activeScanReportDelayMs = 0L
            lastBatchFlushMs = 0L
            activeScanStartElapsedMs = null
            callbacks.hwLogger.logEvent("BLE_SCAN_SECURITY_ERROR", mapOf("error" to se.message))
        } catch (e: Exception) {
            isScanning = false
            activeScanMode = -1
            activeScanReportDelayMs = 0L
            lastBatchFlushMs = 0L
            activeScanStartElapsedMs = null
            callbacks.hwLogger.logEvent("BLE_SCAN_ERROR", mapOf("error" to e.message))
        }
    }

    @SuppressLint("MissingPermission")
    fun stopBleScan(force: Boolean = false) {
        cancelAllPendingRunnables()
        scanConfirmState = ScanConfirmState.IDLE
        activeScanFilters = emptyList()
        activeScanSettings = null
        activeScanStartElapsedMs = null
        if (!isScanning && !force) return
        try {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                if (activeScanReportDelayMs > 0L) {
                    runCatching { bleScanner?.flushPendingScanResults(bleScanCallback) }
                }
                bleScanner?.stopScan(bleScanCallback)
            }
        } catch (_: Exception) {
        } finally {
            isScanning = false
            activeScanMode = -1
            activeScanReportDelayMs = 0L
            lastBatchFlushMs = 0L
        }
    }

    fun resetSessionState() {
        stopBleScan(force = true)
        lastSeenBleDevice = null
        lastFdcdBleDevice = null
        lastConnectableQingpingDevice = null
        lastFe95FrameCntByMac.clear()
        lastNonFdcdLogMsByMac.clear()
        lastAnyScanResultMs = 0L
        lastBatchFlushMs = 0L
        if (!callbacks.isSleepingForAbsentCompanion()) {
            startBleScan()
        }
    }

    private val parcelUuidQingping: ParcelUuid by lazy(LazyThreadSafetyMode.NONE) {
        ParcelUuid.fromString(QingpingBleParser.QINGPING_SERVICE_UUID_STRING)
    }
    private val parcelUuidBtHomeV2: ParcelUuid by lazy(LazyThreadSafetyMode.NONE) {
        ParcelUuid.fromString(QingpingBleParser.BTHOME_V2_SERVICE_UUID_STRING)
    }
    private val parcelUuidTestQingping: ParcelUuid by lazy(LazyThreadSafetyMode.NONE) {
        ParcelUuid.fromString(QingpingBleParser.TEST_QINGPING_SERVICE_UUID_STRING)
    }
    private val parcelUuidTestBtHomeV2: ParcelUuid by lazy(LazyThreadSafetyMode.NONE) {
        ParcelUuid.fromString(QingpingBleParser.TEST_BTHOME_V2_SERVICE_UUID_STRING)
    }
    private val parcelUuidFe95: ParcelUuid by lazy(LazyThreadSafetyMode.NONE) {
        ParcelUuid.fromString(AqlCollectorService.XIAOMI_MIBEACON_SERVICE_UUID_STRING)
    }
    private val parcelUuidTestFe95: ParcelUuid by lazy(LazyThreadSafetyMode.NONE) {
        ParcelUuid.fromString(QingpingBleParser.TEST_MIBEACON_SERVICE_UUID_STRING)
    }

    private fun parcelUuidFor(uuidString: String): ParcelUuid = when (uuidString) {
        QingpingBleParser.QINGPING_SERVICE_UUID_STRING -> parcelUuidQingping
        QingpingBleParser.BTHOME_V2_SERVICE_UUID_STRING -> parcelUuidBtHomeV2
        AqlCollectorService.XIAOMI_MIBEACON_SERVICE_UUID_STRING -> parcelUuidFe95
        QingpingBleParser.TEST_QINGPING_SERVICE_UUID_STRING -> parcelUuidTestQingping
        QingpingBleParser.TEST_BTHOME_V2_SERVICE_UUID_STRING -> parcelUuidTestBtHomeV2
        QingpingBleParser.TEST_MIBEACON_SERVICE_UUID_STRING -> parcelUuidTestFe95
        else -> ParcelUuid.fromString(uuidString)
    }

    private fun extractServiceDataPayloads(record: ScanRecord): Pair<ByteArray?, ByteArray?> =
        extractTelemetryServiceDataPayloads(identifierMode) { uuid ->
            record.getServiceData(parcelUuidFor(uuid))
        }

    private val bleScanCallback = object : ScanCallback() {
        override fun onScanFailed(errorCode: Int) {
            val handleFailure: () -> Unit = {
                when (decideOnScanFailedAction(errorCode, isScanning, scanConfirmState)) {
                    ScanFailedAction.IGNORE_STOPPED -> Unit
                    ScanFailedAction.CONFIRM_RUNNING -> markScanConfirmedRunning()
                    ScanFailedAction.TREAT_AS_FAILURE -> {
                        cancelConfirmCheck()
                        scanConfirmState = ScanConfirmState.IDLE
                        activeScanFilters = emptyList()
                        activeScanSettings = null
                        activeScanStartElapsedMs = null
                        isScanning = false
                        activeScanMode = -1
                        activeScanReportDelayMs = 0L
                        lastBatchFlushMs = 0L
                        callbacks.hwLogger.logEvent("BLE_SCAN_FAILED", mapOf("error_code" to errorCode))
                        cancelFailureRetry()
                        val runnable = Runnable {
                            pendingFailureRetryRunnable = null
                            stopBleScan(force = true)
                            if (!callbacks.isSleepingForAbsentCompanion()) {
                                startBleScan()
                            }
                        }
                        pendingFailureRetryRunnable = runnable
                        mainHandler.postDelayed(runnable, SCAN_FAILURE_RETRY_DELAY_MS)
                    }
                }
            }
            if (Looper.myLooper() == mainHandler.looper) {
                handleFailure()
            } else {
                mainHandler.post(handleFailure)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val nowMs = System.currentTimeMillis()
            lastAnyScanResultMs = nowMs
            processScanResult(result, packetTimestampMs = nowMs, preExtractedPayloads = null)
        }

        @SuppressLint("MissingPermission")
        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            if (results.isEmpty()) return
            val batchNowMs = System.currentTimeMillis()
            lastAnyScanResultMs = batchNowMs
            val nowElapsedNanos = SystemClock.elapsedRealtimeNanos()
            val sorted = results.sortedBy { it.timestampNanos }
            val lastEmittedKeyByMac = HashMap<String, Pair<ByteArray, Long>>()
            for (result in sorted) {
                val packetWallMs = reconstructBatchPacketWallTimeMs(
                    batchReceivedWallMs = batchNowMs,
                    nowElapsedNanos = nowElapsedNanos,
                    resultTimestampNanos = result.timestampNanos
                )
                val record = result.scanRecord ?: continue
                val extracted = extractServiceDataPayloads(record)
                val payloadBytes = extracted.first ?: extracted.second
                if (payloadBytes != null) {
                    val mac = result.device?.address ?: "unknown"
                    val prev = lastEmittedKeyByMac[mac]
                    if (prev != null &&
                        prev.first.contentEquals(payloadBytes) &&
                        (packetWallMs - prev.second) < AqlCollectorService.BLE_BATCH_DEDUP_WINDOW_MS
                    ) {
                        continue
                    }
                    lastEmittedKeyByMac[mac] = payloadBytes to packetWallMs
                }
                processScanResult(result, packetTimestampMs = packetWallMs, preExtractedPayloads = extracted)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun processScanResult(
        result: ScanResult,
        packetTimestampMs: Long,
        preExtractedPayloads: Pair<ByteArray?, ByteArray?>?
    ) {
        val record = result.scanRecord ?: return
        val (serviceData, btHomeServiceData) = preExtractedPayloads ?: extractServiceDataPayloads(record)

        val devName = record.deviceName ?: result.device?.name ?: ""
        val mac = result.device?.address ?: "unknown"
        if (serviceData == null && btHomeServiceData == null) {
            val nowMs = System.currentTimeMillis()
            val lastLoggedMs = lastNonFdcdLogMsByMac[mac] ?: 0L
            val fe95Bytes = extractMiBeaconServiceData(identifierMode) { uuid ->
                record.getServiceData(parcelUuidFor(uuid))
            }
            val fe95Header = QingpingBleParser.parseFe95Header(fe95Bytes)
            val isQingpingNamed = isMatchingNonFdcdMonitor(identifierMode, devName, fe95Header)

            if (fe95Header != null && isQingpingNamed) {
                val prevCnt = lastFe95FrameCntByMac[mac]
                lastFe95FrameCntByMac[mac] = fe95Header.frameCounter
                if (isFe95FrameCounterReset(prevCnt, fe95Header.frameCounter)) {
                    callbacks.hwLogger.logEvent(
                        "BLE_FE95_FRAME_CNT_RESET",
                        mapOf(
                            "cfg_epoch" to callbacks.devConfig.configEpoch,
                            "mac" to mac,
                            "prev_cnt" to prevCnt,
                            "new_cnt" to fe95Header.frameCounter,
                            "fe95_ctrl" to fe95Header.frameCtrlHex
                        )
                    )
                }
            }

            if (isQingpingNamed) {
                lastConnectableQingpingDevice = result.device
                lastSeenBleDevice = result.device
                callbacks.onRealBleHeard(nowMs)
                callbacks.onNonFdcdQingpingHeard(result.device, nowMs)
            }

            if (nowMs - lastLoggedMs >= 15_000L) {
                lastNonFdcdLogMsByMac[mac] = nowMs
                val isDevMode = callbacks.isDeveloperModeEnabled()
                val shouldAppendUiLog = !strictFdcdFilterEnabled || isQingpingNamed
                if (isDevMode || shouldAppendUiLog) {
                    val rawBytes = record.bytes ?: ByteArray(0)
                    val rawHex = QingpingBleParser.toHexString(rawBytes)
                    val serviceDataKeys = record.serviceData?.keys?.joinToString(",") { it.uuid.toString() } ?: ""
                    if (isDevMode) {
                        val serviceUuids = record.serviceUuids?.joinToString(",") { it.uuid.toString() } ?: ""
                        val eventMap = LinkedHashMap<String, Any?>()
                        eventMap["mac"] = mac
                        eventMap["device_name"] = devName
                        eventMap["rssi_dbm"] = result.rssi
                        if (fe95Header != null) {
                            eventMap["fe95_cnt"] = fe95Header.frameCounter
                            eventMap["fe95_ctrl"] = fe95Header.frameCtrlHex
                        }
                        eventMap["service_uuids"] = serviceUuids
                        eventMap["service_data_uuids"] = serviceDataKeys
                        eventMap["raw_hex"] = rawHex
                        callbacks.hwLogger.logEvent("BLE_ADV_NON_FDCD", eventMap)
                    }
                    if (shouldAppendUiLog && (isDevMode || callbacks.hasBoundUiClients())) {
                        mainHandler.post {
                            val cntTag = fe95Header?.let { " cnt=${it.frameCounter}" } ?: ""
                            callbacks.appendRawFrameLog("NON-FDCD [$devName / $mac$cntTag] RSSI=${result.rssi} sd=[$serviceDataKeys]: $rawHex")
                            callbacks.notifyListeners()
                        }
                    }
                }
            }
            return
        }

        lastFdcdBleDevice = result.device
        lastSeenBleDevice = result.device
        val nowMs = System.currentTimeMillis()
        val decoded = if (serviceData != null) {
            QingpingBleParser.parseServiceData(serviceData, timestampMs = packetTimestampMs, rssiDbm = result.rssi)
        } else {
            QingpingBleParser.parseBtHomeV2ServiceData(
                btHomeServiceData!!,
                deviceAddress = mac,
                deviceName = devName,
                timestampMs = packetTimestampMs,
                rssiDbm = result.rssi
            )
        }
        if (decoded == null) {
            if (callbacks.isDeveloperModeEnabled()) {
                val rawUnparsed = serviceData ?: btHomeServiceData ?: ByteArray(0)
                callbacks.hwLogger.logEvent(
                    "BLE_ADV_FDCD_UNPARSED",
                    mapOf(
                        "mac" to result.device.address,
                        "rssi_dbm" to result.rssi,
                        "raw_hex" to QingpingBleParser.toHexString(rawUnparsed)
                    )
                )
            }
            return
        }

        val isUnprovisionedQingping = !decoded.isShutdownZeroFrame &&
            !decoded.isBtHomeV2 &&
            !decoded.isProvisionedNormalMode
        val gattTarget = if (isUnprovisionedQingping) resolveConnectableQingpingDevice() else null
        if (!decoded.isShutdownZeroFrame) {
            callbacks.onRealBleHeard(nowMs)
        }

        val otaBleAddress = result.device?.address
        val advertisedName = devName.takeIf { it.isNotBlank() }
        mainHandler.post {
            callbacks.onDecodedFrameFromScan(
                decoded = decoded,
                overTheAirBleAddress = otaBleAddress,
                advertisedDeviceName = advertisedName
            )
            if (isUnprovisionedQingping) {
                callbacks.onFdcdUnprovisionedHeard(
                    gattTarget,
                    packetTimestampMs,
                    nowMs
                )
            }
        }
    }

    companion object {
        fun isFe95FrameCounterReset(prevCount: Int?, newCount: Int): Boolean =
            prevCount != null && prevCount in 5..245 && newCount <= 3

        fun chooseBleScanMode(
            strictFdcdFilterEnabled: Boolean,
            collectorState: ExcursionStateMachine.CollectorState,
            hasActiveGattOrOta: Boolean,
            needsActiveUnprovisionedGattDiscovery: Boolean,
            isRecentCompanionWake: Boolean,
            isExternalPowerConnected: Boolean = false,
            batteryScanProfile: AqlCollectorService.BatteryScanProfile = AqlCollectorService.BatteryScanProfile.BALANCED,
            hasBoundUiClients: Boolean = false
        ): Int {
            if (!strictFdcdFilterEnabled || hasActiveGattOrOta || needsActiveUnprovisionedGattDiscovery) {
                return ScanSettings.SCAN_MODE_LOW_LATENCY
            }
            if (collectorState == ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE &&
                !isRecentCompanionWake
            ) {
                return ScanSettings.SCAN_MODE_LOW_POWER
            }
            if (isExternalPowerConnected || batteryScanProfile == AqlCollectorService.BatteryScanProfile.MAX_SAMPLES) {
                return ScanSettings.SCAN_MODE_LOW_LATENCY
            }
            if (batteryScanProfile == AqlCollectorService.BatteryScanProfile.BATTERY_SAVER &&
                collectorState == ExcursionStateMachine.CollectorState.STATIONARY_KNOWN_AP &&
                !hasBoundUiClients
            ) {
                return ScanSettings.SCAN_MODE_LOW_POWER
            }
            return ScanSettings.SCAN_MODE_BALANCED
        }

        fun shouldIncludeFe95ScanFilter(
            hasActiveGattOrOta: Boolean,
            collectorState: ExcursionStateMachine.CollectorState,
            keepAliveStrategy: AqlCollectorService.KeepAlivePayloadStrategy,
            isConfirmedPassiveBroadcast: Boolean
        ): Boolean {
            if (hasActiveGattOrOta) return true
            if (collectorState == ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE) return true
            return keepAliveStrategy != AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE &&
                !isConfirmedPassiveBroadcast
        }

        fun chooseBleScanReportDelayMs(
            isOffloadedBatchingSupported: Boolean,
            strictFdcdFilterEnabled: Boolean,
            collectorState: ExcursionStateMachine.CollectorState,
            hasActiveGattOrOta: Boolean,
            needsActiveUnprovisionedGattDiscovery: Boolean,
            isRecentCompanionWake: Boolean,
            isExternalPowerConnected: Boolean,
            batteryScanProfile: AqlCollectorService.BatteryScanProfile,
            hasBoundUiClients: Boolean,
            msSinceLastUiUnbind: Long,
            isConfirmedPassiveBroadcast: Boolean,
            isLocationActive: Boolean = false
        ): Long {
            val eligible = isOffloadedBatchingSupported &&
                strictFdcdFilterEnabled &&
                !hasActiveGattOrOta &&
                !needsActiveUnprovisionedGattDiscovery &&
                !isRecentCompanionWake &&
                !isExternalPowerConnected &&
                batteryScanProfile != AqlCollectorService.BatteryScanProfile.MAX_SAMPLES &&
                !hasBoundUiClients &&
                msSinceLastUiUnbind >= AqlCollectorService.BLE_BATCH_POST_UNBIND_GRACE_MS &&
                collectorState != ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE &&
                isConfirmedPassiveBroadcast
            if (!eligible) return 0L
            return if (batteryScanProfile == AqlCollectorService.BatteryScanProfile.BATTERY_SAVER &&
                !isLocationActive
            ) {
                AqlCollectorService.BATTERY_SAVER_BLE_BATCH_REPORT_DELAY_MS
            } else {
                AqlCollectorService.BACKGROUND_BLE_BATCH_REPORT_DELAY_MS
            }
        }

        const val DEFAULT_BATCH_PACKET_MAX_AGE_MS = 600_000L
        const val BATCH_STALE_FLUSH_THRESHOLD_MS = 45_000L
        const val BATCH_FLUSH_MIN_INTERVAL_MS = 30_000L
        const val BATCHED_NO_RESULTS_RESTART_MS = 180_000L
        const val BATCHED_NO_RESULTS_MIN_RUN_MS = 240_000L
        const val MAX_SCAN_STARTS_PER_THROTTLE_WINDOW = 4
        const val SCAN_START_THROTTLE_WINDOW_MS = 31_000L
        const val SCAN_REFUSED_RETRY_DELAY_MS = 10_000L
        const val SCAN_CONFIRM_CHECK_DELAY_MS = 1_000L
        const val SCAN_CONFIRM_ANSWER_TIMEOUT_MS = 1_000L
        const val SCAN_FAILED_ALREADY_STARTED = 1
        const val SCAN_FAILURE_RETRY_DELAY_MS = 1_500L

        internal fun removeRefusedScanStart(
            recentStartTimestampsMs: ArrayDeque<Long>,
            refusedStartElapsedMs: Long?
        ): Boolean {
            if (refusedStartElapsedMs == null) return false
            val idx = recentStartTimestampsMs.lastIndexOf(refusedStartElapsedMs)
            if (idx < 0) return false
            recentStartTimestampsMs.removeAt(idx)
            return true
        }

        internal fun decideOnScanFailedAction(
            errorCode: Int,
            isScanning: Boolean,
            confirmState: ScanConfirmState
        ): ScanFailedAction {
            if (!isScanning) return ScanFailedAction.IGNORE_STOPPED
            if (errorCode == SCAN_FAILED_ALREADY_STARTED &&
                confirmState == ScanConfirmState.AWAITING_PROBE_ANSWER
            ) {
                return ScanFailedAction.CONFIRM_RUNNING
            }
            return ScanFailedAction.TREAT_AS_FAILURE
        }

        internal fun decideScanResyncAction(
            isScanning: Boolean,
            isSleeping: Boolean,
            configChanged: Boolean,
            force: Boolean,
            msSinceLastScanStart: Long,
            minSwitchIntervalMs: Long,
            throttleDelayMs: Long
        ): ScanResyncAction {
            if (!isScanning || isSleeping || !configChanged) return ScanResyncAction.NO_CHANGE
            if (!force && msSinceLastScanStart < minSwitchIntervalMs) return ScanResyncAction.SKIP_MIN_INTERVAL
            if (throttleDelayMs > 0L) return ScanResyncAction.DEFER_FOR_THROTTLE
            return ScanResyncAction.RESTART_NOW
        }

        internal fun computeScanStartThrottleDelayMs(
            recentStartTimestampsMs: ArrayDeque<Long>,
            nowMs: Long,
            maxStartsPerWindow: Int = MAX_SCAN_STARTS_PER_THROTTLE_WINDOW,
            windowMs: Long = SCAN_START_THROTTLE_WINDOW_MS
        ): Long {
            while (recentStartTimestampsMs.isNotEmpty() &&
                (nowMs - recentStartTimestampsMs.first()) >= windowMs
            ) {
                recentStartTimestampsMs.removeFirst()
            }
            if (recentStartTimestampsMs.size < maxStartsPerWindow) {
                return 0L
            }
            val elapsedSinceOldest = nowMs - recentStartTimestampsMs.first()
            return (windowMs - elapsedSinceOldest).coerceIn(1L, windowMs)
        }

        fun shouldFlushPendingBatchResults(
            isScanning: Boolean,
            activeReportDelayMs: Long,
            msSinceAnyResult: Long,
            msSinceLastFlush: Long
        ): Boolean {
            val staleThresholdMs = maxOf(BATCH_STALE_FLUSH_THRESHOLD_MS, activeReportDelayMs + 30_000L)
            return isScanning &&
                activeReportDelayMs > 0L &&
                msSinceAnyResult >= staleThresholdMs &&
                msSinceLastFlush >= BATCH_FLUSH_MIN_INTERVAL_MS
        }

        fun reconstructBatchPacketWallTimeMs(
            batchReceivedWallMs: Long,
            nowElapsedNanos: Long,
            resultTimestampNanos: Long,
            maxAgeMs: Long = DEFAULT_BATCH_PACKET_MAX_AGE_MS
        ): Long {
            val ageMs = ((nowElapsedNanos - resultTimestampNanos) / 1_000_000L).coerceIn(0L, maxAgeMs)
            return batchReceivedWallMs - ageMs
        }

        fun shouldRestartBleScan(
            isScanning: Boolean,
            strictFdcdFilterEnabled: Boolean,
            collectorState: ExcursionStateMachine.CollectorState,
            msSinceStart: Long,
            msSinceAnyResult: Long,
            activeReportDelayMs: Long = 0L
        ): String? {
            if (!isScanning) return null
            if (!strictFdcdFilterEnabled && msSinceStart >= 4 * 60_000L) {
                return "broad_refresh"
            }
            if (strictFdcdFilterEnabled && collectorState == ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE) {
                return if (msSinceStart >= AqlCollectorService.IDLE_HARDWARE_SCAN_REFRESH_MS) "idle_refresh" else null
            }
            val noResultsThresholdMs = if (activeReportDelayMs > 0L) {
                maxOf(BATCHED_NO_RESULTS_RESTART_MS, activeReportDelayMs * 3L)
            } else {
                60_000L
            }
            val minRunMs = if (activeReportDelayMs > 0L) {
                maxOf(BATCHED_NO_RESULTS_MIN_RUN_MS, activeReportDelayMs * 4L)
            } else {
                120_000L
            }
            if (msSinceAnyResult >= noResultsThresholdMs && msSinceStart >= minRunMs) {
                return "no_results"
            }
            return null
        }

        data class BleScanFilterSpec(
            val serviceDataUuids: List<String>,
            val deviceNames: List<String>
        )

        fun telemetryScanServiceUuidStrings(mode: BleIdentifierMode): List<String> = when (mode) {
            BleIdentifierMode.REAL_ONLY -> listOf(
                QingpingBleParser.QINGPING_SERVICE_UUID_STRING,
                QingpingBleParser.BTHOME_V2_SERVICE_UUID_STRING
            )
            BleIdentifierMode.TEST_ONLY -> listOf(
                QingpingBleParser.TEST_QINGPING_SERVICE_UUID_STRING,
                QingpingBleParser.TEST_BTHOME_V2_SERVICE_UUID_STRING
            )
            BleIdentifierMode.REAL_AND_TEST -> listOf(
                QingpingBleParser.QINGPING_SERVICE_UUID_STRING,
                QingpingBleParser.BTHOME_V2_SERVICE_UUID_STRING,
                QingpingBleParser.TEST_QINGPING_SERVICE_UUID_STRING,
                QingpingBleParser.TEST_BTHOME_V2_SERVICE_UUID_STRING
            )
        }

        fun buildScanFilterSpec(mode: BleIdentifierMode, includeFe95: Boolean): BleScanFilterSpec {
            val uuids = ArrayList<String>(6)
            uuids.addAll(telemetryScanServiceUuidStrings(mode))
            if (includeFe95) {
                if (mode.acceptRealBeacons) {
                    uuids.add(AqlCollectorService.XIAOMI_MIBEACON_SERVICE_UUID_STRING)
                }
                if (mode.acceptTestBeacons) {
                    uuids.add(QingpingBleParser.TEST_MIBEACON_SERVICE_UUID_STRING)
                }
            }
            val names = ArrayList<String>(2)
            if (mode.acceptRealBeacons) {
                names.add(AqlCollectorService.QINGPING_AIR_MONITOR_LITE_NAME)
            }
            if (mode.acceptTestBeacons) {
                names.add(QingpingBleParser.TEST_MONITOR_DEVICE_NAME)
            }
            return BleScanFilterSpec(serviceDataUuids = uuids, deviceNames = names)
        }

        internal inline fun extractTelemetryServiceDataPayloads(
            mode: BleIdentifierMode,
            lookupServiceData: (String) -> ByteArray?
        ): Pair<ByteArray?, ByteArray?> {
            if (mode.acceptRealBeacons) {
                val qingping = lookupServiceData(QingpingBleParser.QINGPING_SERVICE_UUID_STRING)
                if (qingping != null) return qingping to null
                val btHome = lookupServiceData(QingpingBleParser.BTHOME_V2_SERVICE_UUID_STRING)
                if (btHome != null) return null to btHome
            }
            if (mode.acceptTestBeacons) {
                val testQingping = lookupServiceData(QingpingBleParser.TEST_QINGPING_SERVICE_UUID_STRING)
                if (testQingping != null) return testQingping to null
                val testBtHome = lookupServiceData(QingpingBleParser.TEST_BTHOME_V2_SERVICE_UUID_STRING)
                if (testBtHome != null) return null to testBtHome
            }
            return null to null
        }

        internal inline fun extractMiBeaconServiceData(
            mode: BleIdentifierMode,
            lookupServiceData: (String) -> ByteArray?
        ): ByteArray? {
            if (mode.acceptRealBeacons) {
                val fe95 = lookupServiceData(AqlCollectorService.XIAOMI_MIBEACON_SERVICE_UUID_STRING)
                if (fe95 != null) return fe95
            }
            if (mode.acceptTestBeacons) {
                val testFe95 = lookupServiceData(QingpingBleParser.TEST_MIBEACON_SERVICE_UUID_STRING)
                if (testFe95 != null) return testFe95
            }
            return null
        }

        internal fun matchesMonitorDeviceName(mode: BleIdentifierMode, deviceName: String): Boolean {
            if (deviceName.isEmpty()) return false
            if (mode.acceptRealBeacons && (
                    deviceName.contains("Qingping", ignoreCase = true) ||
                        deviceName.contains("ClearGrass", ignoreCase = true) ||
                        deviceName.contains("Air Monitor", ignoreCase = true) ||
                        deviceName.contains("CGDN1", ignoreCase = true)
                    )
            ) {
                return true
            }
            if (mode.acceptTestBeacons &&
                deviceName.contains(QingpingBleParser.TEST_MONITOR_DEVICE_NAME, ignoreCase = true)
            ) {
                return true
            }
            return false
        }

        internal fun isMatchingNonFdcdMonitor(
            mode: BleIdentifierMode,
            deviceName: String,
            miBeaconHeader: QingpingBleParser.Fe95MiBeaconHeader?
        ): Boolean {
            val isCgdn1MiBeacon = miBeaconHeader?.productId == QingpingBleParser.XIAOMI_MIBEACON_CGDN1_PRODUCT_ID
            return isCgdn1MiBeacon || matchesMonitorDeviceName(mode, deviceName)
        }
    }
}
