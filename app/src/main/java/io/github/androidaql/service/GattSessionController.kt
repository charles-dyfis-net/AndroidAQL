package io.github.androidaql.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import io.github.androidaql.ble.QingpingBleParser
import io.github.androidaql.engine.ExcursionStateMachine
import io.github.androidaql.storage.BleCollectionMode
import io.github.androidaql.util.HardwareDiagnosticLogger
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages CGDN1 Bluetooth GATT connections, service discovery, keep-alive pokes, Wi-Fi provisioning,
 * OTA firmware upgrades (including 60s inactivity watchdog), and one-shot developer GATT scripts.
 */
internal class GattSessionController(
    private val context: Context,
    private val mainHandler: Handler,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        val devConfig: AqlCollectorService.DevKeepAliveConfig
        val hwLogger: HardwareDiagnosticLogger
        fun getLastSampledFrame(): QingpingBleParser.DecodedQingpingFrame?
        fun resolveConnectableQingpingDevice(): BluetoothDevice?
        fun getLastSeenBleDevice(): BluetoothDevice?
        fun isSleepingForAbsentCompanion(): Boolean
        fun stopBleScan()
        fun startBleScan()
        fun appendRawFrameLog(entry: String)
        fun notifyListeners()
    }

    private var activeGatt: BluetoothGatt? = null
    private var isGattProbeInFlight: Boolean = false

    @Volatile
    private var pendingOneShotGattScript: String? = null

    @Volatile
    private var pendingWifiCredentials: Pair<String, String>? = null

    @Volatile
    private var pendingOtaUrl: String? = null

    @Volatile
    var isOtaUpgradeInFlight: Boolean = false
        private set

    private var otaInactivityTimeoutRunnable: Runnable? = null
    private var authReplyTimeoutRunnable: Runnable? = null
    private var pendingReconnectRunnable: Runnable? = null

    var gattStatusText: String = "Disconnected (Passive Mode)"
        private set
    private val gattServicesLog = mutableListOf<String>()
    private var lastPeriodicGattPokeMs: Long = 0L
    private var hasCompletedInitialGattDiscovery: Boolean = false
    private var lastAutoGattAttemptMs: Long = 0L
    private var gattSessionSeq: Int = 0
    private var lastWindowReset1101Ms: Long = 0L
    private var lastMonitorHeardMs: Long = 0L

    fun getGattDiscoveredServicesSnapshot(): List<String> = gattServicesLog.toList()

    fun setGattStatusText(status: String) {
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

    fun hasActiveGattSession(): Boolean =
        isOtaUpgradeInFlight || isGattProbeInFlight || activeGatt != null || pendingReconnectRunnable != null

    fun hasActiveGattOrPendingOps(): Boolean =
        hasActiveGattSession() ||
            pendingOtaUrl != null ||
            pendingWifiCredentials != null ||
            pendingOneShotGattScript != null

    fun needsActiveUnprovisionedGattDiscovery(): Boolean {
        val sampled = callbacks.getLastSampledFrame() ?: return false
        return callbacks.devConfig.strategy != AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE &&
            !sampled.isProvisionedNormalMode &&
            !sampled.isBtHomeV2 &&
            !hasCompletedInitialGattDiscovery
    }

    fun isInUnprovisionedGattKeepAliveWindow(nowMs: Long): Boolean {
        val frame = callbacks.getLastSampledFrame() ?: return false
        val lastHeardMs = maxOf(frame.timestampMs, lastMonitorHeardMs)
        return QingpingGattProtocol.isWithinUnprovisionedKeepAliveWindow(
            strategy = callbacks.devConfig.strategy,
            isProvisionedNormalMode = frame.isProvisionedNormalMode,
            isBtHomeV2 = frame.isBtHomeV2,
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

    fun onExcursionStarted(nowMs: Long) {
        // If the monitor was already awake at Home under 0509_ONLY for >= 10 minutes before stepping out
        // in Always 24m Reset mode, arm a 11 01 window reset so the trip starts with a fresh 30m timer.
        if (QingpingGattProtocol.shouldArm24mWindowResetOnExcursionStart(
                strategy = callbacks.devConfig.strategy,
                isProvisionedNormalMode = callbacks.getLastSampledFrame()?.isProvisionedNormalMode,
                lastWindowReset1101Ms = lastWindowReset1101Ms,
                nowMs = nowMs
            )
        ) {
            lastWindowReset1101Ms = nowMs - 24L * 60_000L
            lastPeriodicGattPokeMs = 0L
        }
    }

    fun onSignalGapCheck(collectorState: ExcursionStateMachine.CollectorState, nowMs: Long) {
        // After a real signal gap (>90s since last GATT poke), re-arm initial GATT discovery so that
        // when the CGDN1 is woken again (touchbar -> Wi-Fi icon) we connect within its setup-mode window.
        if ((collectorState == ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE ||
                collectorState == ExcursionStateMachine.CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED) &&
            activeGatt == null &&
            (nowMs - lastPeriodicGattPokeMs) > 90_000L
        ) {
            hasCompletedInitialGattDiscovery = false
        }
    }

    fun onNonFdcdQingpingHeard(device: BluetoothDevice, nowMs: Long) {
        lastMonitorHeardMs = nowMs
        val cfg = callbacks.devConfig
        val intervalMs = cfg.intervalSec * 1000L
        val retryMs = cfg.retryCooldownSec * 1000L
        val periodicDue = hasCompletedInitialGattDiscovery &&
            cfg.triggerOnFe95Adv &&
            (nowMs - lastPeriodicGattPokeMs) >= intervalMs
        if (!isOtaUpgradeInFlight &&
            cfg.strategy != AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE &&
            callbacks.getLastSampledFrame()?.isProvisionedNormalMode != true &&
            (!hasCompletedInitialGattDiscovery || periodicDue) &&
            activeGatt == null &&
            pendingReconnectRunnable == null &&
            (nowMs - lastAutoGattAttemptMs) >= retryMs
        ) {
            lastAutoGattAttemptMs = nowMs
            mainHandler.post {
                connectGattInternal(device, disconnectAfterDiscovery = true)
            }
        }
    }

    fun onFdcdUnprovisionedHeard(gattTarget: BluetoothDevice?, packetTimestampMs: Long, nowMs: Long) {
        lastMonitorHeardMs = packetTimestampMs
        val cfg = callbacks.devConfig
        val retryMs = cfg.retryCooldownSec * 1000L
        if (!isOtaUpgradeInFlight &&
            cfg.strategy != AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE &&
            !hasCompletedInitialGattDiscovery &&
            activeGatt == null &&
            pendingReconnectRunnable == null &&
            gattTarget != null &&
            (nowMs - lastAutoGattAttemptMs) >= retryMs
        ) {
            lastAutoGattAttemptMs = nowMs
            mainHandler.post {
                connectGattInternal(gattTarget, disconnectAfterDiscovery = true)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun triggerManualGattInspection() {
        val dev = callbacks.resolveConnectableQingpingDevice() ?: callbacks.getLastSeenBleDevice()
        if (dev == null) {
            gattStatusText = "No CGDN1 BLE device seen yet to connect GATT"
            callbacks.notifyListeners()
            return
        }
        connectGattInternal(dev, disconnectAfterDiscovery = false)
    }

    @SuppressLint("MissingPermission")
    fun triggerImmediateKeepAlivePoke(reason: String = "manual_poke") {
        val cfg = callbacks.devConfig
        if (isOtaUpgradeInFlight && reason != "adb_ota_upgrade") {
            callbacks.hwLogger.logEvent(
                "DEV_GATT_POKE_SUPPRESSED",
                mapOf("cfg_epoch" to cfg.configEpoch, "reason" to reason)
            )
            return
        }
        val dev = callbacks.resolveConnectableQingpingDevice() ?: callbacks.getLastSeenBleDevice()
        if (dev == null) {
            if (reason == "adb_ota_upgrade") {
                isOtaUpgradeInFlight = false
                pendingOtaUrl = null
                callbacks.hwLogger.logEvent(
                    "DEV_OTA_REFUSED",
                    mapOf("cfg_epoch" to cfg.configEpoch, "reason" to "no_ble_device_seen")
                )
            } else if (reason == "adb_wifi_config") {
                pendingWifiCredentials = null
                callbacks.hwLogger.logEvent(
                    "DEV_WIFI_CONFIG_STATUS",
                    mapOf(
                        "cfg_epoch" to cfg.configEpoch,
                        "connected" to false,
                        "reason" to "no_ble_device_seen"
                    )
                )
            }
            gattStatusText = "No CGDN1 BLE device seen yet to poke GATT"
            callbacks.notifyListeners()
            return
        }
        callbacks.hwLogger.logEvent(
            "DEV_MANUAL_POKE",
            mapOf(
                "cfg_epoch" to cfg.configEpoch,
                "strategy" to cfg.strategy.id,
                "mac" to dev.address,
                "reason" to reason
            )
        )
        val shouldDisconnect = reason != "adb_ota_upgrade"
        connectGattInternal(dev, disconnectAfterDiscovery = shouldDisconnect)
    }

    @SuppressLint("MissingPermission")
    fun manageGattMode(@Suppress("UNUSED_PARAMETER") effectiveMode: BleCollectionMode) {
        if (isOtaUpgradeInFlight) {
            return
        }
        val nowMs = System.currentTimeMillis()
        val dev = callbacks.resolveConnectableQingpingDevice()
        val sampled = callbacks.getLastSampledFrame()
        val lastHeardMs = maxOf(sampled?.timestampMs ?: 0L, lastMonitorHeardMs)
        val cfg = callbacks.devConfig
        val intervalMs = cfg.intervalSec * 1000L
        val retryMs = cfg.retryCooldownSec * 1000L

        val isPassiveBroadcastActive = sampled?.isBtHomeV2 == true ||
            sampled?.isProvisionedNormalMode == true
        if (cfg.strategy == AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE || isPassiveBroadcastActive) {
            if (activeGatt != null && !isGattProbeInFlight) {
                disconnectGatt()
                gattStatusText = when {
                    sampled?.isBtHomeV2 == true -> "Passive (BTHome v2 Broadcast Active)"
                    sampled?.isProvisionedNormalMode == true -> "Passive (Provisioned 0x88 Broadcast Active)"
                    else -> "Disconnected (Dev Strategy: NONE_PASSIVE)"
                }
            } else if (activeGatt == null && sampled?.isProvisionedNormalMode == true &&
                cfg.strategy != AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE
            ) {
                gattStatusText = "Passive (Provisioned 0x88 Broadcast Active)"
            }
            return
        }

        // Periodic connect-write-disconnect keep-alive (runs both in STATIONARY_KNOWN_AP and
        // IDLE_OUT_OF_RANGE as long as monitorRecentlyHeard is within the 11-minute post-GATT window).
        if (QingpingGattProtocol.shouldInitiatePeriodicGattKeepAlive(
                isOtaInFlight = isOtaUpgradeInFlight,
                strategy = cfg.strategy,
                isPassiveBroadcastActive = isPassiveBroadcastActive,
                hasDevice = dev != null,
                hasActiveGatt = activeGatt != null || pendingReconnectRunnable != null,
                lastHeardMs = lastHeardMs,
                lastPeriodicPokeMs = lastPeriodicGattPokeMs,
                lastAutoAttemptMs = lastAutoGattAttemptMs,
                intervalMs = intervalMs,
                retryMs = retryMs,
                nowMs = nowMs
            ) && dev != null
        ) {
            lastAutoGattAttemptMs = nowMs
            connectGattInternal(dev, disconnectAfterDiscovery = true)
        }
    }

    private fun cancelOtaWatchdog() {
        otaInactivityTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        otaInactivityTimeoutRunnable = null
    }

    private fun cancelAuthReplyTimeout() {
        authReplyTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        authReplyTimeoutRunnable = null
    }

    private fun cancelPendingReconnect() {
        pendingReconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingReconnectRunnable = null
    }

    private fun scheduleReconnect(delayMs: Long, action: () -> Unit) {
        cancelPendingReconnect()
        val runnable = object : Runnable {
            override fun run() {
                if (pendingReconnectRunnable === this) {
                    pendingReconnectRunnable = null
                }
                action()
            }
        }
        pendingReconnectRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    fun resetSessionState() {
        pendingOneShotGattScript = null
        pendingWifiCredentials = null
        pendingOtaUrl = null
        disconnectGatt(clearOtaFlag = true)
        gattServicesLog.clear()
        hasCompletedInitialGattDiscovery = false
        lastPeriodicGattPokeMs = 0L
        lastAutoGattAttemptMs = 0L
        lastWindowReset1101Ms = 0L
        lastMonitorHeardMs = 0L
        gattStatusText = "Disconnected (Session Reset)"
    }

    @SuppressLint("MissingPermission")
    fun disconnectGatt(clearOtaFlag: Boolean = true) {
        cancelOtaWatchdog()
        cancelAuthReplyTimeout()
        cancelPendingReconnect()
        if (clearOtaFlag) {
            isOtaUpgradeInFlight = false
        }
        try {
            activeGatt?.disconnect()
            activeGatt?.close()
        } catch (_: Exception) {
        } finally {
            isGattProbeInFlight = false
            activeGatt = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectGattInternal(
        device: BluetoothDevice,
        disconnectAfterDiscovery: Boolean,
        connectAttempt: Int = 1,
        maxConnectAttempts: Int = QingpingGattProtocol.DEFAULT_MAX_CONNECT_ATTEMPTS,
        explicitOtaUrl: String? = null,
        explicitWifiCreds: Pair<String, String>? = null
    ) {
        val hwLogger = callbacks.hwLogger
        val sessionOtaUrl = explicitOtaUrl ?: pendingOtaUrl.also { pendingOtaUrl = null }
        val isOtaSession = sessionOtaUrl != null
        val sessionWifiCreds = explicitWifiCreds ?: if (isOtaSession) {
            null
        } else {
            pendingWifiCredentials.also { pendingWifiCredentials = null }
        }
        val isWifiSession = sessionWifiCreds != null
        val hadActiveGatt = activeGatt != null
        val isExplicitSession = isOtaSession || isWifiSession || pendingOneShotGattScript != null
        disconnectGatt(clearOtaFlag = !isOtaSession)
        if (isOtaSession) {
            isOtaUpgradeInFlight = true
        }
        if (hadActiveGatt && isExplicitSession) {
            gattStatusText = "Closing previous GATT session before explicit command; connecting in ${QingpingGattProtocol.EXPLICIT_PREEMPT_SETTLE_DELAY_MS}ms..."
            callbacks.appendRawFrameLog(gattStatusText)
            callbacks.notifyListeners()
            scheduleReconnect(QingpingGattProtocol.EXPLICIT_PREEMPT_SETTLE_DELAY_MS) {
                connectGattInternal(
                    device = device,
                    disconnectAfterDiscovery = disconnectAfterDiscovery,
                    connectAttempt = connectAttempt,
                    maxConnectAttempts = maxConnectAttempts,
                    explicitOtaUrl = sessionOtaUrl,
                    explicitWifiCreds = sessionWifiCreds
                )
            }
            return
        }
        callbacks.stopBleScan()
        val shouldAutoDisconnect = disconnectAfterDiscovery && !isOtaSession
        val sessionId = ++gattSessionSeq
        val sessionStartMs = System.currentTimeMillis()
        val sessionCfg = callbacks.devConfig
        var connectedOk = false
        var disconnectHandled = false
        var servicesCount = 0
        var summaryLogged = false
        var otaFwChar: BluetoothGattCharacteristic? = null
        val sessionOpsQueue = ArrayDeque<QueuedGattStep>()
        var servicesDiscoveredOk = false
        var plannedSetupWriteCount = 0
        var requiresSetupWrites = false
        var isOneShotScriptSession = false
        var awaitingAuthConfirmReply = false
        var authRejected = false
        var authTimedOut = false
        val sessionSetupError = AtomicBoolean(false)
        var hasWrittenTerminalCommand = false
        val wifiTerminalStatusLogged = AtomicBoolean(false)
        var pendingPairingAuthToken: ByteArray? = null
        var wifiAssocResultReceived = false
        var activeDrainRunnable: Runnable? = null
        val writesSent = mutableListOf<String>()
        val notifiesRcvd = mutableListOf<String>()
        val readsRcvd = mutableListOf<String>()

        fun emitSessionSummary(disconnectStatus: Int) {
            if (summaryLogged) return
            summaryLogged = true
            hwLogger.logEvent(
                "GATT_SESSION_SUMMARY",
                mapOf(
                    "session_id" to sessionId,
                    "cfg_epoch" to sessionCfg.configEpoch,
                    "strategy" to sessionCfg.strategy.id,
                    "is_ota" to isOtaSession,
                    "mac" to device.address,
                    "duration_ms" to (System.currentTimeMillis() - sessionStartMs),
                    "connected_ok" to connectedOk,
                    "services_cnt" to servicesCount,
                    "disconnect_status" to disconnectStatus,
                    "writes" to writesSent.joinToString(","),
                    "notifies" to notifiesRcvd.joinToString(","),
                    "reads_cnt" to readsRcvd.size
                )
            )
        }

        fun armOtaWatchdog(gatt: BluetoothGatt, timeoutMs: Long = 60_000L) {
            cancelOtaWatchdog()
            val runnable = Runnable {
                if (activeGatt !== gatt || !isOtaUpgradeInFlight) return@Runnable
                hwLogger.logEvent(
                    "DEV_OTA_STATUS",
                    mapOf(
                        "session_id" to sessionId,
                        "cfg_epoch" to sessionCfg.configEpoch,
                        "state" to "timeout",
                        "timeout_ms" to timeoutMs
                    )
                )
                isOtaUpgradeInFlight = false
                gattStatusText = "OTA #$sessionId timed out after ${timeoutMs / 1000L}s without 000E reply"
                callbacks.appendRawFrameLog(gattStatusText)
                emitSessionSummary(0)
                disconnectGatt(clearOtaFlag = true)
                if (!callbacks.isSleepingForAbsentCompanion()) {
                    callbacks.startBleScan()
                }
                callbacks.notifyListeners()
            }
            otaInactivityTimeoutRunnable = runnable
            mainHandler.postDelayed(runnable, timeoutMs)
        }

        fun armAuthReplyTimeout(
            gatt: BluetoothGatt,
            timeoutMs: Long = QingpingGattProtocol.AUTH_CONFIRM_REPLY_TIMEOUT_MS
        ) {
            cancelAuthReplyTimeout()
            val runnable = Runnable {
                if (activeGatt !== gatt || !awaitingAuthConfirmReply) return@Runnable
                awaitingAuthConfirmReply = false
                authTimedOut = true
                pendingPairingAuthToken = null
                sessionOpsQueue.clear()
                hwLogger.logEvent(
                    "GATT_AUTH_TIMEOUT",
                    mapOf(
                        "session_id" to sessionId,
                        "cfg_epoch" to sessionCfg.configEpoch,
                        "mac" to device.address,
                        "timeout_ms" to timeoutMs
                    )
                )
                if (isOtaSession) {
                    cancelOtaWatchdog()
                    isOtaUpgradeInFlight = false
                    hwLogger.logEvent(
                        "DEV_OTA_STATUS",
                        mapOf(
                            "session_id" to sessionId,
                            "cfg_epoch" to sessionCfg.configEpoch,
                            "state" to "timeout",
                            "timeout_ms" to timeoutMs
                        )
                    )
                }
                if (isWifiSession) {
                    wifiTerminalStatusLogged.set(true)
                    hwLogger.logEvent(
                        "DEV_WIFI_CONFIG_STATUS",
                        mapOf(
                            "session_id" to sessionId,
                            "cfg_epoch" to sessionCfg.configEpoch,
                            "connected" to false,
                            "reason" to "auth_timeout"
                        )
                    )
                }
                gattStatusText = "GATT #$sessionId auth reply timed out after ${timeoutMs / 1000L}s"
                callbacks.appendRawFrameLog(gattStatusText)
                emitSessionSummary(0)
                disconnectGatt(clearOtaFlag = true)
                if (!callbacks.isSleepingForAbsentCompanion()) {
                    callbacks.startBleScan()
                }
                callbacks.notifyListeners()
            }
            authReplyTimeoutRunnable = runnable
            mainHandler.postDelayed(runnable, timeoutMs)
        }

        isGattProbeInFlight = true
        lastAutoGattAttemptMs = sessionStartMs
        gattStatusText = if (isOtaSession) {
            "Connecting OTA #$sessionId to ${device.address}..."
        } else {
            "Connecting GATT #$sessionId (${sessionCfg.strategy.id}) to ${device.address}..."
        }
        callbacks.notifyListeners()

        activeGatt = device.connectGatt(
            context,
            false,
            object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    hwLogger.logEvent(
                        "GATT_CONNECTION_STATE",
                        mapOf(
                            "session_id" to sessionId,
                            "cfg_epoch" to sessionCfg.configEpoch,
                            "mac" to device.address,
                            "status" to status,
                            "new_state" to newState
                        )
                    )
                    mainHandler.post {
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            connectedOk = true
                            gattStatusText = if (isOtaSession) {
                                "Connected OTA #$sessionId (${device.address}) — Discovering services..."
                            } else {
                                "Connected GATT #$sessionId (${device.address}) — Discovering services..."
                            }
                            gatt.discoverServices()
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            if (disconnectHandled) return@post
                            disconnectHandled = true
                            cancelOtaWatchdog()
                            cancelAuthReplyTimeout()
                            val hasRemainingNonWaitOps = sessionOpsQueue.any { it !is QueuedGattStep.Wait }
                            if (QingpingGattProtocol.shouldMarkSetupDiscoveryComplete(
                                    servicesDiscoveredOk = servicesDiscoveredOk,
                                    hasRemainingNonWaitOps = hasRemainingNonWaitOps,
                                    awaitingAuthConfirmReply = awaitingAuthConfirmReply,
                                    authRejected = authRejected,
                                    authTimedOut = authTimedOut,
                                    requiresSetupWrites = requiresSetupWrites,
                                    plannedSetupWriteCount = plannedSetupWriteCount
                                )
                            ) {
                                hasCompletedInitialGattDiscovery = true
                                lastPeriodicGattPokeMs = System.currentTimeMillis()
                            } else if (connectedOk) {
                                lastAutoGattAttemptMs = System.currentTimeMillis()
                            }
                            awaitingAuthConfirmReply = false
                            pendingPairingAuthToken = null
                            sessionOpsQueue.clear()
                            if (QingpingGattProtocol.shouldRetryExplicitSessionDisconnect(
                                    connectedOk = connectedOk,
                                    isOtaSession = isOtaSession,
                                    isWifiSession = isWifiSession,
                                    hasPendingOneShotScript = pendingOneShotGattScript != null,
                                    hasWrittenTerminalCommand = hasWrittenTerminalCommand,
                                    authRejected = authRejected,
                                    authTimedOut = authTimedOut,
                                    setupError = sessionSetupError.get(),
                                    connectAttempt = connectAttempt,
                                    maxConnectAttempts = maxConnectAttempts
                                )
                            ) {
                                emitSessionSummary(status)
                                isGattProbeInFlight = false
                                if (activeGatt === gatt) {
                                    activeGatt?.close()
                                    activeGatt = null
                                } else {
                                    gatt.close()
                                }
                                gattStatusText = if (connectedOk) {
                                    "BLE link dropped before explicit command (status=$status, attempt $connectAttempt/$maxConnectAttempts); retrying in ${QingpingGattProtocol.EXPLICIT_RETRY_DELAY_MS / 1000.0}s..."
                                } else {
                                    "BLE connect status=$status (attempt $connectAttempt/$maxConnectAttempts); retrying in ${QingpingGattProtocol.EXPLICIT_RETRY_DELAY_MS / 1000.0}s..."
                                }
                                callbacks.appendRawFrameLog(gattStatusText)
                                callbacks.notifyListeners()
                                scheduleReconnect(QingpingGattProtocol.EXPLICIT_RETRY_DELAY_MS) {
                                    connectGattInternal(
                                        device = device,
                                        disconnectAfterDiscovery = disconnectAfterDiscovery,
                                        connectAttempt = connectAttempt + 1,
                                        maxConnectAttempts = maxConnectAttempts,
                                        explicitOtaUrl = sessionOtaUrl,
                                        explicitWifiCreds = sessionWifiCreds
                                    )
                                }
                                return@post
                            }
                            if (isOtaSession) {
                                if (isOtaUpgradeInFlight) {
                                    hwLogger.logEvent(
                                        "DEV_OTA_STATUS",
                                        mapOf(
                                            "session_id" to sessionId,
                                            "cfg_epoch" to sessionCfg.configEpoch,
                                            "state" to "disconnected",
                                            "status" to status
                                        )
                                    )
                                }
                                isOtaUpgradeInFlight = false
                            }
                            if (isWifiSession && wifiTerminalStatusLogged.compareAndSet(false, true)) {
                                hwLogger.logEvent(
                                    "DEV_WIFI_CONFIG_STATUS",
                                    mapOf(
                                        "session_id" to sessionId,
                                        "cfg_epoch" to sessionCfg.configEpoch,
                                        "connected" to false,
                                        "reason" to "disconnected",
                                        "status" to status
                                    )
                                )
                            }
                            emitSessionSummary(status)
                            gattStatusText = "GATT #$sessionId Disconnected (status=$status, strategy=${sessionCfg.strategy.id})"
                            isGattProbeInFlight = false
                            if (activeGatt === gatt) {
                                activeGatt?.close()
                                activeGatt = null
                            } else {
                                gatt.close()
                            }
                            if (!callbacks.isSleepingForAbsentCompanion()) {
                                callbacks.startBleScan()
                            }
                        }
                        callbacks.notifyListeners()
                    }
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    val summary = mutableListOf<String>()
                    val plannedSteps = mutableListOf<QueuedGattStep>()
                    var localPlannedWriteCount = 0
                    servicesCount = gatt.services.size

                    for (svc in gatt.services) {
                        val isQingpingCustom = svc.uuid.toString()
                            .equals(QingpingBleParser.QINGPING_GATT_SERVICE_UUID, ignoreCase = true)
                        val tag = if (isQingpingCustom) " [QINGPING CUSTOM]" else ""
                        summary.add("Service: ${svc.uuid}$tag")
                        for (ch in svc.characteristics) {
                            val descStr = ch.descriptors.joinToString(",") { it.uuid.toString() }
                            summary.add("  └─ Char: ${ch.uuid} (props=0x${Integer.toHexString(ch.properties)}, descs=[$descStr])")
                        }
                    }

                    fun findFwRevisionChar(): BluetoothGattCharacteristic? =
                        gatt.services
                            .asSequence()
                            .flatMap { it.characteristics.asSequence() }
                            .firstOrNull {
                                it.uuid.toString().startsWith("00002a26", ignoreCase = true) &&
                                    (it.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0
                            }

                    fun queueCharRead(ch: BluetoothGattCharacteristic?) {
                        if (ch == null) return
                        plannedSteps.add(
                            QueuedGattStep.Run {
                                try {
                                    gatt.readCharacteristic(ch)
                                } catch (_: Exception) {
                                }
                                false
                            }
                        )
                    }

                    if (!hasCompletedInitialGattDiscovery &&
                        !isOtaSession &&
                        !isWifiSession
                    ) {
                        for (svc in gatt.services) {
                            val isQingpingCustom = svc.uuid.toString()
                                .equals(QingpingBleParser.QINGPING_GATT_SERVICE_UUID, ignoreCase = true)
                            if (!isQingpingCustom) {
                                for (ch in svc.characteristics) {
                                    if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) {
                                        queueCharRead(ch)
                                    }
                                }
                            }
                        }
                    }

                    val qingpingSvc = gatt.services.firstOrNull {
                        it.uuid.toString().equals(QingpingBleParser.QINGPING_GATT_SERVICE_UUID, ignoreCase = true)
                    }
                    val oneShotScript = pendingOneShotGattScript.also {
                        if (!isOtaSession && !isWifiSession) {
                            pendingOneShotGattScript = null
                        }
                    }
                    isOneShotScriptSession = !isOtaSession && !isWifiSession && oneShotScript != null

                    fun findCustomChar(vararg prefixes: String): BluetoothGattCharacteristic? {
                        val svc = qingpingSvc ?: return null
                        return svc.characteristics.firstOrNull { ch ->
                            val u = ch.uuid.toString().lowercase(Locale.US)
                            prefixes.any { p -> u.startsWith(p) }
                        }
                    }

                    fun resolveWriteType(ch: BluetoothGattCharacteristic): Int =
                        if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        } else {
                            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        }

                    fun queueCccdEnable(ch: BluetoothGattCharacteristic?) {
                        if (ch == null) return
                        plannedSteps.add(
                            QueuedGattStep.Run {
                                try {
                                    gatt.setCharacteristicNotification(ch, true)
                                    val cccd = ch.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
                                    if (cccd != null) {
                                        gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                                    }
                                } catch (_: Exception) {
                                }
                                false
                            }
                        )
                    }

                    fun queueCharWrite(
                        ch: BluetoothGattCharacteristic?,
                        op: QingpingGattProtocol.PlannedGattOp.WriteChar,
                        otaChunkCount: Int = 0
                    ) {
                        if (ch == null) return
                        localPlannedWriteCount++
                        val writeType = resolveWriteType(ch)
                        plannedSteps.add(
                            QueuedGattStep.Run {
                                var pausedForAuth = false
                                try {
                                    val loggedHex = if (op.redactPayload) {
                                        "<redacted>"
                                    } else {
                                        QingpingBleParser.toHexString(op.payload)
                                    }
                                    if (op.waitsForAuthConfirmReply) {
                                        awaitingAuthConfirmReply = true
                                        armAuthReplyTimeout(gatt)
                                        pausedForAuth = true
                                    }
                                    val rc = gatt.writeCharacteristic(ch, op.payload, writeType)
                                    if (op.marksTerminalExplicitWrite) {
                                        hasWrittenTerminalCommand = true
                                    }
                                    writesSent.add(op.summaryLabel)
                                    hwLogger.logEvent(
                                        "GATT_CHAR_WRITE",
                                        mapOf(
                                            "session_id" to sessionId,
                                            "mac" to device.address,
                                            "char_uuid" to ch.uuid.toString(),
                                            "step" to op.stepLabel,
                                            "payload_hex" to loggedHex,
                                            "rc" to rc
                                        )
                                    )
                                    if (op.marksWindowReset1101) {
                                        lastWindowReset1101Ms = System.currentTimeMillis()
                                    }
                                    if (op.armsOtaWatchdogOnComplete) {
                                        gattStatusText = "OTA #$sessionId URL sent ($otaChunkCount chunks); awaiting 000E replies (60s timeout for flash erase)..."
                                        callbacks.appendRawFrameLog(gattStatusText)
                                        armOtaWatchdog(gatt, 60_000L)
                                        callbacks.notifyListeners()
                                    }
                                } catch (_: Exception) {
                                    if (pausedForAuth) {
                                        awaitingAuthConfirmReply = false
                                        cancelAuthReplyTimeout()
                                        pausedForAuth = false
                                    }
                                }
                                pausedForAuth
                            }
                        )
                    }

                    var setupError = false
                    var localPendingPairingToken: ByteArray? = null
                    try {
                        val writeCharA = findCustomChar("00000001", "22210001")
                        val notifyCharA = findCustomChar("00000002", "22210002")
                        val writeCharB = findCustomChar("0000000d", "0000000f")
                        val notifyCharB = findCustomChar("0000000e", "00000010")
                        val writeCharC = findCustomChar("00000017")
                        val notifyCharC = findCustomChar("00000018")
                        otaFwChar = findFwRevisionChar()

                        if (QingpingGattProtocol.shouldRetryIncompleteExplicitDiscovery(
                                isOtaSession = isOtaSession,
                                isWifiSession = isWifiSession,
                                gattStatus = status,
                                hasQingpingService = qingpingSvc != null,
                                hasPairAWrite = writeCharA != null,
                                hasPairBWrite = writeCharB != null,
                                connectAttempt = connectAttempt,
                                maxConnectAttempts = maxConnectAttempts
                            )
                        ) {
                            val discoveredServicesCount = gatt.services.size
                            hwLogger.logEvent(
                                "GATT_SERVICES_DISCOVERED",
                                mapOf(
                                    "session_id" to sessionId,
                                    "cfg_epoch" to sessionCfg.configEpoch,
                                    "mac" to device.address,
                                    "status" to status,
                                    "services_count" to discoveredServicesCount
                                )
                            )
                            mainHandler.post {
                                if (disconnectHandled || activeGatt !== gatt) return@post
                                disconnectHandled = true
                                cancelOtaWatchdog()
                                cancelAuthReplyTimeout()
                                awaitingAuthConfirmReply = false
                                pendingPairingAuthToken = null
                                sessionOpsQueue.clear()
                                emitSessionSummary(status)
                                isGattProbeInFlight = false
                                try {
                                    gatt.disconnect()
                                    gatt.close()
                                } catch (_: Exception) {
                                }
                                activeGatt = null
                                gattStatusText = "GATT #$sessionId incomplete discovery (status=$status, services=$discoveredServicesCount, attempt $connectAttempt/$maxConnectAttempts); retrying in ${QingpingGattProtocol.EXPLICIT_RETRY_DELAY_MS}ms..."
                                callbacks.appendRawFrameLog(gattStatusText)
                                callbacks.notifyListeners()
                                scheduleReconnect(QingpingGattProtocol.EXPLICIT_RETRY_DELAY_MS) {
                                    connectGattInternal(
                                        device = device,
                                        disconnectAfterDiscovery = disconnectAfterDiscovery,
                                        connectAttempt = connectAttempt + 1,
                                        maxConnectAttempts = maxConnectAttempts,
                                        explicitOtaUrl = sessionOtaUrl,
                                        explicitWifiCreds = sessionWifiCreds
                                    )
                                }
                            }
                            return
                        }

                        fun enqueuePlannedOps(ops: List<QingpingGattProtocol.PlannedGattOp>, otaChunkCount: Int = 0) {
                            for (op in ops) {
                                when (op) {
                                    QingpingGattProtocol.PlannedGattOp.ReadFirmwareRevision -> queueCharRead(otaFwChar)
                                    is QingpingGattProtocol.PlannedGattOp.EnableCccd -> when (op.pair) {
                                        QingpingGattProtocol.CharPair.PAIR_A -> queueCccdEnable(notifyCharA)
                                        QingpingGattProtocol.CharPair.PAIR_B -> queueCccdEnable(notifyCharB)
                                        QingpingGattProtocol.CharPair.PAIR_C -> queueCccdEnable(notifyCharC)
                                    }
                                    is QingpingGattProtocol.PlannedGattOp.WriteChar -> {
                                        val ch = when (op.pair) {
                                            QingpingGattProtocol.CharPair.PAIR_A -> writeCharA
                                            QingpingGattProtocol.CharPair.PAIR_B -> writeCharB
                                            QingpingGattProtocol.CharPair.PAIR_C -> writeCharC
                                        }
                                        queueCharWrite(ch, op, otaChunkCount)
                                    }
                                    QingpingGattProtocol.PlannedGattOp.CheckWifiAssocTimeout -> {
                                        plannedSteps.add(
                                            QueuedGattStep.Run {
                                                if (isWifiSession && !wifiAssocResultReceived && activeGatt === gatt) {
                                                    wifiTerminalStatusLogged.set(true)
                                                    hwLogger.logEvent(
                                                        "DEV_WIFI_CONFIG_STATUS",
                                                        mapOf(
                                                            "session_id" to sessionId,
                                                            "cfg_epoch" to sessionCfg.configEpoch,
                                                            "connected" to false,
                                                            "reason" to "timeout"
                                                        )
                                                    )
                                                    gattStatusText = "Wi-Fi config #$sessionId: timed out awaiting association reply"
                                                    callbacks.appendRawFrameLog(gattStatusText)
                                                    callbacks.notifyListeners()
                                                }
                                                false
                                            }
                                        )
                                    }
                                    is QingpingGattProtocol.PlannedGattOp.Wait ->
                                        plannedSteps.add(QueuedGattStep.Wait(op.durationMs))
                                }
                            }
                        }

                        val nowMs = System.currentTimeMillis()
                        val epochSec = nowMs / 1000L
                        if (isOtaSession) {
                            check(qingpingSvc != null && writeCharB != null) {
                                "Missing Pair B write characteristic (000D) for OTA"
                            }
                            val savedToken = ServicePreferences.getSavedAuthToken(context, device.address)
                            if (writeCharA != null && savedToken == null &&
                                callbacks.getLastSampledFrame()?.isProvisionedNormalMode == true
                            ) {
                                error("No saved auth token for configured 0x88 monitor; hold touch-bar ~7s to re-pair")
                            }
                            val hasPairAAuth = writeCharA != null && savedToken != null
                            val authToken = savedToken ?: ByteArray(ServicePreferences.AUTH_TOKEN_BYTE_LENGTH)
                            val plan = QingpingGattProtocol.planOtaSessionOps(
                                otaUrl = sessionOtaUrl!!,
                                authToken = authToken,
                                hasPairAWrite = hasPairAAuth
                            )
                            enqueuePlannedOps(plan.ops, otaChunkCount = plan.chunkCount)
                        } else if (sessionWifiCreds != null) {
                            check(qingpingSvc != null && writeCharA != null && writeCharB != null) {
                                "Missing Pair A/Pair B characteristics for Wi-Fi configuration"
                            }
                            when (
                                val authPlan = QingpingGattProtocol.resolveWifiSessionAuthPlan(
                                    isProvisionedNormalMode = callbacks.getLastSampledFrame()?.isProvisionedNormalMode,
                                    savedToken = ServicePreferences.getSavedAuthToken(context, device.address)
                                )
                            ) {
                                is QingpingGattProtocol.WifiSessionAuthPlan.UseSavedToken -> {
                                    val ops = QingpingGattProtocol.planWifiProvisioningOps(
                                        ssid = sessionWifiCreds.first,
                                        password = sessionWifiCreds.second,
                                        authToken = authPlan.token,
                                        epochSec = epochSec,
                                        bindNewToken = false
                                    )
                                    enqueuePlannedOps(ops)
                                }
                                QingpingGattProtocol.WifiSessionAuthPlan.BindNewToken -> {
                                    val authToken = ServicePreferences.generateRandomAuthToken()
                                    localPendingPairingToken = authToken
                                    val ops = QingpingGattProtocol.planWifiProvisioningOps(
                                        ssid = sessionWifiCreds.first,
                                        password = sessionWifiCreds.second,
                                        authToken = authToken,
                                        epochSec = epochSec,
                                        bindNewToken = true
                                    )
                                    enqueuePlannedOps(ops)
                                }
                                QingpingGattProtocol.WifiSessionAuthPlan.MissingSavedTokenInProvisionedMode -> {
                                    setupError = true
                                    sessionSetupError.set(true)
                                    wifiTerminalStatusLogged.set(true)
                                    hwLogger.logEvent(
                                        "DEV_WIFI_CONFIG_STATUS",
                                        mapOf(
                                            "session_id" to sessionId,
                                            "cfg_epoch" to sessionCfg.configEpoch,
                                            "connected" to false,
                                            "reason" to "no_saved_token"
                                        )
                                    )
                                    mainHandler.post {
                                        gattStatusText = "Wi-Fi config #$sessionId failed: no saved token for 0x88 monitor (hold touch-bar ~7s to re-pair)"
                                        callbacks.appendRawFrameLog(gattStatusText)
                                        emitSessionSummary(status)
                                        disconnectGatt(clearOtaFlag = true)
                                        if (!callbacks.isSleepingForAbsentCompanion()) {
                                            callbacks.startBleScan()
                                        }
                                        callbacks.notifyListeners()
                                    }
                                }
                                QingpingGattProtocol.WifiSessionAuthPlan.UnknownMonitorMode -> {
                                    setupError = true
                                    sessionSetupError.set(true)
                                    wifiTerminalStatusLogged.set(true)
                                    hwLogger.logEvent(
                                        "DEV_WIFI_CONFIG_STATUS",
                                        mapOf(
                                            "session_id" to sessionId,
                                            "cfg_epoch" to sessionCfg.configEpoch,
                                            "connected" to false,
                                            "reason" to "unknown_mode"
                                        )
                                    )
                                    mainHandler.post {
                                        gattStatusText = "Wi-Fi config #$sessionId failed: monitor mode unknown (await telemetry advert and retry)"
                                        callbacks.appendRawFrameLog(gattStatusText)
                                        emitSessionSummary(status)
                                        disconnectGatt(clearOtaFlag = true)
                                        if (!callbacks.isSleepingForAbsentCompanion()) {
                                            callbacks.startBleScan()
                                        }
                                        callbacks.notifyListeners()
                                    }
                                }
                            }
                        } else if (qingpingSvc != null && oneShotScript != null) {
                            val rotatesToken = QingpingGattProtocol.scriptIncludesAuthInit(oneShotScript) && writeCharA != null
                            val authToken = if (rotatesToken) {
                                ServicePreferences.generateRandomAuthToken().also { localPendingPairingToken = it }
                            } else {
                                ServicePreferences.getOrCreateAuthToken(context, device.address)
                            }
                            val ops = QingpingGattProtocol.planOneShotScriptOps(
                                script = oneShotScript,
                                authToken = authToken,
                                epochSec = epochSec
                            )
                            enqueuePlannedOps(ops)
                        } else if (qingpingSvc != null &&
                            sessionCfg.strategy == AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP
                        ) {
                            if (callbacks.getLastSampledFrame()?.isProvisionedNormalMode != true && writeCharA != null) {
                                val authToken = ServicePreferences.generateRandomAuthToken()
                                localPendingPairingToken = authToken
                                val ops = QingpingGattProtocol.planAutoOfflineSetupOps(
                                    authToken = authToken,
                                    epochSec = epochSec,
                                    hasPairBWrite = writeCharB != null
                                )
                                enqueuePlannedOps(ops)
                            }
                        } else if (qingpingSvc != null && writeCharA != null) {
                            val candidateToken = ServicePreferences.generateRandomAuthToken()
                            val ops = QingpingGattProtocol.planPeriodicKeepAliveOps(
                                strategy = sessionCfg.strategy,
                                authToken = candidateToken,
                                epochSec = epochSec,
                                lastWindowReset1101Ms = lastWindowReset1101Ms,
                                nowMs = nowMs
                            )
                            if (ops.any { it is QingpingGattProtocol.PlannedGattOp.WriteChar && it.marksWindowReset1101 }) {
                                localPendingPairingToken = candidateToken
                            }
                            enqueuePlannedOps(ops)
                        }
                    } catch (e: Exception) {
                        setupError = true
                        sessionSetupError.set(true)
                        val errMsg = e.message ?: e.javaClass.simpleName
                        hwLogger.logEvent(
                            "DEV_GATT_SCRIPT_ERROR",
                            mapOf(
                                "session_id" to sessionId,
                                "cfg_epoch" to sessionCfg.configEpoch,
                                "is_ota" to isOtaSession,
                                "error" to errMsg
                            )
                        )
                        if (isOtaSession) {
                            hwLogger.logEvent(
                                "DEV_OTA_STATUS",
                                mapOf(
                                    "session_id" to sessionId,
                                    "cfg_epoch" to sessionCfg.configEpoch,
                                    "state" to "error",
                                    "error" to errMsg
                                )
                            )
                            isOtaUpgradeInFlight = false
                        }
                        if (isWifiSession) {
                            wifiTerminalStatusLogged.set(true)
                            hwLogger.logEvent(
                                "DEV_WIFI_CONFIG_STATUS",
                                mapOf(
                                    "session_id" to sessionId,
                                    "cfg_epoch" to sessionCfg.configEpoch,
                                    "connected" to false,
                                    "reason" to "setup_error",
                                    "error" to errMsg
                                )
                            )
                        }
                        mainHandler.post {
                            gattStatusText = "GATT #$sessionId setup error: $errMsg"
                            callbacks.appendRawFrameLog(gattStatusText)
                            emitSessionSummary(status)
                            disconnectGatt(clearOtaFlag = true)
                            if (!callbacks.isSleepingForAbsentCompanion()) {
                                callbacks.startBleScan()
                            }
                            callbacks.notifyListeners()
                        }
                    }

                    hwLogger.logEvent(
                        "GATT_SERVICES_DISCOVERED",
                        mapOf(
                            "session_id" to sessionId,
                            "cfg_epoch" to sessionCfg.configEpoch,
                            "mac" to device.address,
                            "status" to status,
                            "services_count" to gatt.services.size
                        )
                    )
                    if (setupError) {
                        return
                    }
                    val discoveredOk = status == BluetoothGatt.GATT_SUCCESS && gatt.services.isNotEmpty()
                    val localRequiresSetupWrites = shouldAutoDisconnect &&
                        !isOtaSession &&
                        !isWifiSession &&
                        !isOneShotScriptSession &&
                        sessionCfg.strategy != AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE

                    val drainRunnable = object : Runnable {
                        override fun run() {
                            if (activeGatt !== gatt || awaitingAuthConfirmReply) return
                            when (val nextStep = sessionOpsQueue.pollFirst()) {
                                is QueuedGattStep.Run -> {
                                    val paused = nextStep.action.invoke()
                                    if (!paused && activeGatt === gatt && !awaitingAuthConfirmReply) {
                                        mainHandler.postDelayed(this, QingpingGattProtocol.GATT_OP_STEP_DELAY_MS)
                                    }
                                }
                                is QueuedGattStep.Wait -> {
                                    mainHandler.postDelayed(this, nextStep.durationMs)
                                }
                                null -> {
                                    val setupComplete = QingpingGattProtocol.shouldMarkSetupDiscoveryComplete(
                                        servicesDiscoveredOk = servicesDiscoveredOk,
                                        hasRemainingNonWaitOps = false,
                                        awaitingAuthConfirmReply = awaitingAuthConfirmReply,
                                        authRejected = authRejected,
                                        authTimedOut = authTimedOut,
                                        requiresSetupWrites = requiresSetupWrites,
                                        plannedSetupWriteCount = plannedSetupWriteCount
                                    )
                                    if (setupComplete) {
                                        hasCompletedInitialGattDiscovery = true
                                        lastPeriodicGattPokeMs = System.currentTimeMillis()
                                    } else {
                                        lastAutoGattAttemptMs = System.currentTimeMillis()
                                    }
                                    if (shouldAutoDisconnect) {
                                        mainHandler.postDelayed({
                                            if (activeGatt === gatt) {
                                                if (setupComplete) {
                                                    lastPeriodicGattPokeMs = System.currentTimeMillis()
                                                } else {
                                                    lastAutoGattAttemptMs = System.currentTimeMillis()
                                                }
                                                isGattProbeInFlight = false
                                                emitSessionSummary(0)
                                                gattStatusText = "GATT #$sessionId Keep-Alive Complete (${sessionCfg.strategy.id})"
                                                disconnectGatt()
                                                if (!callbacks.isSleepingForAbsentCompanion()) {
                                                    callbacks.startBleScan()
                                                }
                                                callbacks.notifyListeners()
                                            }
                                        }, 800L)
                                    } else {
                                        if (setupComplete) {
                                            lastPeriodicGattPokeMs = System.currentTimeMillis()
                                        }
                                        if (!isOtaSession) {
                                            isGattProbeInFlight = false
                                            gattStatusText = "GATT #$sessionId Held Open (${sessionCfg.strategy.id})"
                                        }
                                        callbacks.notifyListeners()
                                    }
                                }
                            }
                        }
                    }
                    activeDrainRunnable = drainRunnable

                    mainHandler.post {
                        if (activeGatt !== gatt) return@post
                        servicesDiscoveredOk = discoveredOk
                        pendingPairingAuthToken = localPendingPairingToken
                        plannedSetupWriteCount = localPlannedWriteCount
                        requiresSetupWrites = localRequiresSetupWrites
                        sessionOpsQueue.addAll(plannedSteps)
                        if (!callbacks.isSleepingForAbsentCompanion()) {
                            callbacks.startBleScan()
                        }
                        gattServicesLog.clear()
                        gattServicesLog.addAll(summary)
                        gattStatusText = if (isOtaSession) {
                            "OTA #$sessionId: queuing ${sessionOpsQueue.size} ops..."
                        } else {
                            "GATT #$sessionId (${sessionCfg.strategy.id}): running ${sessionOpsQueue.size} ops..."
                        }
                        callbacks.notifyListeners()
                        mainHandler.postDelayed(drainRunnable, 150L)
                    }
                }

                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray,
                    status: Int
                ) {
                    val hex = QingpingBleParser.toHexString(value)
                    val ascii = value.map { b ->
                        val c = b.toInt() and 0xFF
                        if (c in 32..126) c.toChar() else '.'
                    }.joinToString("")
                    readsRcvd.add("${characteristic.uuid.toString().take(8)}:$ascii")
                    hwLogger.logEvent(
                        "GATT_CHAR_READ",
                        mapOf(
                            "session_id" to sessionId,
                            "mac" to device.address,
                            "char_uuid" to characteristic.uuid.toString(),
                            "status" to status,
                            "raw_hex" to hex,
                            "ascii" to ascii
                        )
                    )
                    mainHandler.post {
                        callbacks.appendRawFrameLog("GATT READ [${characteristic.uuid.toString().take(8)}]: $hex ($ascii)")
                        callbacks.notifyListeners()
                    }
                }

                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
                    val hex = QingpingBleParser.toHexString(value)
                    val charPrefix = characteristic.uuid.toString().substring(4, 8).lowercase(Locale.US)
                    notifiesRcvd.add("$charPrefix:$hex")
                    hwLogger.logEvent(
                        "GATT_CHAR_NOTIFY",
                        mapOf(
                            "session_id" to sessionId,
                            "mac" to device.address,
                            "char_uuid" to characteristic.uuid.toString(),
                            "raw_hex" to hex
                        )
                    )
                    val pairAStatus = QingpingGattProtocol.parsePairAStatusNotify(charPrefix, value)
                    val wifiAssocConnected = QingpingGattProtocol.parseWifiAssocNotify(charPrefix, value)
                    val otaStatus = if (isOtaSession && charPrefix == "000e") {
                        QingpingBleParser.parsePairBOtaNotify(value)
                    } else {
                        null
                    }
                    mainHandler.post {
                        callbacks.appendRawFrameLog("GATT NOTIFY [${characteristic.uuid.toString().take(8)}]: $hex")
                        if (activeGatt === gatt &&
                            QingpingGattProtocol.shouldCommitPendingPairingToken(
                                pairAStatus = pairAStatus,
                                hasPendingPairingToken = pendingPairingAuthToken != null
                            )
                        ) {
                            val tokenToCommit = pendingPairingAuthToken
                            pendingPairingAuthToken = null
                            if (tokenToCommit != null) {
                                ServicePreferences.saveAuthToken(context, tokenToCommit, device.address)
                            }
                        }
                        if (pairAStatus != null && pairAStatus.cmd == 0x02 && activeGatt === gatt) {
                            if (pairAStatus.isOk) {
                                if (awaitingAuthConfirmReply) {
                                    awaitingAuthConfirmReply = false
                                    cancelAuthReplyTimeout()
                                    activeDrainRunnable?.let {
                                        mainHandler.postDelayed(it, QingpingGattProtocol.GATT_OP_STEP_DELAY_MS)
                                    }
                                }
                            } else if (!isOneShotScriptSession) {
                                awaitingAuthConfirmReply = false
                                authRejected = true
                                pendingPairingAuthToken = null
                                cancelAuthReplyTimeout()
                                sessionOpsQueue.clear()
                                hwLogger.logEvent(
                                    "GATT_AUTH_REJECTED",
                                    mapOf(
                                        "session_id" to sessionId,
                                        "cfg_epoch" to sessionCfg.configEpoch,
                                        "mac" to device.address,
                                        "cmd" to pairAStatus.cmd,
                                        "status_code" to pairAStatus.statusCode,
                                        "raw_hex" to hex
                                    )
                                )
                                if (isOtaSession) {
                                    cancelOtaWatchdog()
                                    isOtaUpgradeInFlight = false
                                    hwLogger.logEvent(
                                        "DEV_OTA_STATUS",
                                        mapOf(
                                            "session_id" to sessionId,
                                            "cfg_epoch" to sessionCfg.configEpoch,
                                            "state" to "rejected",
                                            "raw_val" to pairAStatus.statusCode,
                                            "raw_hex" to hex,
                                            "error_detail" to QingpingBleParser.describePairBOtaRejectCode(pairAStatus.statusCode)
                                        )
                                    )
                                }
                                if (isWifiSession) {
                                    wifiTerminalStatusLogged.set(true)
                                    hwLogger.logEvent(
                                        "DEV_WIFI_CONFIG_STATUS",
                                        mapOf(
                                            "session_id" to sessionId,
                                            "cfg_epoch" to sessionCfg.configEpoch,
                                            "connected" to false,
                                            "reason" to "auth_rejected",
                                            "raw_hex" to hex
                                        )
                                    )
                                }
                                gattStatusText = "GATT #$sessionId auth rejected ($hex)"
                                callbacks.appendRawFrameLog(gattStatusText)
                                emitSessionSummary(0)
                                disconnectGatt(clearOtaFlag = true)
                                if (!callbacks.isSleepingForAbsentCompanion()) {
                                    callbacks.startBleScan()
                                }
                                callbacks.notifyListeners()
                                return@post
                            }
                        }
                        if (wifiAssocConnected != null && activeGatt === gatt) {
                            wifiAssocResultReceived = true
                            wifiTerminalStatusLogged.set(true)
                            hwLogger.logEvent(
                                "DEV_WIFI_CONFIG_STATUS",
                                mapOf(
                                    "session_id" to sessionId,
                                    "cfg_epoch" to sessionCfg.configEpoch,
                                    "connected" to wifiAssocConnected,
                                    "raw_hex" to hex
                                )
                            )
                            gattStatusText = if (wifiAssocConnected) {
                                "Wi-Fi config #$sessionId: associated & DHCP OK ($hex)"
                            } else {
                                "Wi-Fi config #$sessionId: association failed ($hex)"
                            }
                        }
                        if (otaStatus != null && activeGatt === gatt) {
                            val rejectDetail = if (otaStatus.state == "rejected") {
                                QingpingBleParser.describePairBOtaRejectCode(otaStatus.rawValue)
                            } else {
                                null
                            }
                            val statusFields = LinkedHashMap<String, Any?>()
                            statusFields["session_id"] = sessionId
                            statusFields["cfg_epoch"] = sessionCfg.configEpoch
                            statusFields["state"] = otaStatus.state
                            statusFields["raw_val"] = otaStatus.rawValue
                            statusFields["progress_pct"] = otaStatus.progressPct
                            statusFields["raw_hex"] = hex
                            if (rejectDetail != null) {
                                statusFields["error_detail"] = rejectDetail
                            }
                            hwLogger.logEvent("DEV_OTA_STATUS", statusFields)
                            when (otaStatus.state) {
                                "progress" -> {
                                    armOtaWatchdog(gatt, 60_000L)
                                    gattStatusText = "OTA #$sessionId in progress: ${otaStatus.progressPct}%"
                                }
                                "rejected" -> {
                                    cancelOtaWatchdog()
                                    isOtaUpgradeInFlight = false
                                    gattStatusText = "OTA #$sessionId rejected: $rejectDetail"
                                    emitSessionSummary(0)
                                    disconnectGatt(clearOtaFlag = true)
                                    if (!callbacks.isSleepingForAbsentCompanion()) {
                                        callbacks.startBleScan()
                                    }
                                }
                                "complete" -> {
                                    cancelOtaWatchdog()
                                    isOtaUpgradeInFlight = false
                                    gattStatusText = "OTA #$sessionId complete (${otaStatus.progressPct}%); reading FW / awaiting reboot"
                                    otaFwChar?.let { ch ->
                                        try {
                                            gatt.readCharacteristic(ch)
                                        } catch (_: Exception) {
                                        }
                                    }
                                    mainHandler.postDelayed({
                                        if (activeGatt === gatt) {
                                            emitSessionSummary(0)
                                            disconnectGatt(clearOtaFlag = true)
                                            callbacks.notifyListeners()
                                        }
                                    }, 2_000L)
                                }
                            }
                        }
                        callbacks.notifyListeners()
                    }
                }
            },
            BluetoothDevice.TRANSPORT_LE
        )
    }

    private sealed class QueuedGattStep {
        data class Run(val action: () -> Boolean) : QueuedGattStep()
        data class Wait(val durationMs: Long) : QueuedGattStep()
    }
}
