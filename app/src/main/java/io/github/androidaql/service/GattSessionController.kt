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
import android.os.Looper
import io.github.androidaql.ble.QingpingBleParser
import io.github.androidaql.engine.ExcursionStateMachine
import io.github.androidaql.storage.BleCollectionMode
import io.github.androidaql.util.HardwareDiagnosticLogger
import java.util.Locale
import java.util.UUID

/**
 * Thin Android BLE effect interpreter around [GattSessionStateMachine].
 *
 * Keeps all `BluetoothGattCallback` events and state transitions single-threaded on `mainHandler`
 * while preserving the existing `AqlCollectorService` / `DevCommandHandler` contract.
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

    private class SessionCharacteristics(
        val writeA: BluetoothGattCharacteristic?,
        val notifyA: BluetoothGattCharacteristic?,
        val writeB: BluetoothGattCharacteristic?,
        val notifyB: BluetoothGattCharacteristic?,
        val writeC: BluetoothGattCharacteristic?,
        val notifyC: BluetoothGattCharacteristic?,
        val fwRevisionRead: BluetoothGattCharacteristic?,
        val initialNonCustomReads: List<BluetoothGattCharacteristic>
    ) {
        fun writeFor(pair: QingpingGattProtocol.CharPair): BluetoothGattCharacteristic? = when (pair) {
            QingpingGattProtocol.CharPair.PAIR_A -> writeA
            QingpingGattProtocol.CharPair.PAIR_B -> writeB
            QingpingGattProtocol.CharPair.PAIR_C -> writeC
        }

        fun notifyFor(pair: QingpingGattProtocol.CharPair): BluetoothGattCharacteristic? = when (pair) {
            QingpingGattProtocol.CharPair.PAIR_A -> notifyA
            QingpingGattProtocol.CharPair.PAIR_B -> notifyB
            QingpingGattProtocol.CharPair.PAIR_C -> notifyC
        }
    }

    private val stateMachine = GattSessionStateMachine()
    private val timers = mutableMapOf<GattSessionStateMachine.TimerKind, Runnable>()
    private val devicesByMac = mutableMapOf<String, BluetoothDevice>()
    private val gattServicesLog = mutableListOf<String>()

    private var activeGatt: BluetoothGatt? = null
    private var activeSessionId: Int = -1
    private var sessionChars: SessionCharacteristics? = null

    val isOtaUpgradeInFlight: Boolean
        get() = stateMachine.isOtaUpgradeInFlight

    val gattStatusText: String
        get() = stateMachine.gattStatusText

    fun getGattDiscoveredServicesSnapshot(): List<String> = gattServicesLog.toList()

    fun setGattStatusText(status: String) {
        stateMachine.setStatusText(status)
    }

    fun queueOtaUpgrade(url: String) {
        stateMachine.queueOtaUpgrade(url)
    }

    fun queueWifiCredentials(ssid: String, password: String) {
        stateMachine.queueWifiCredentials(ssid, password)
    }

    fun queueOneShotGattScript(script: String) {
        stateMachine.queueOneShotGattScript(script)
    }

    fun hasActiveGattSession(): Boolean = stateMachine.hasActiveGattSession()

    fun hasActiveGattOrPendingOps(): Boolean = stateMachine.hasActiveGattOrPendingOps()

    fun needsActiveUnprovisionedGattDiscovery(): Boolean =
        stateMachine.needsActiveUnprovisionedGattDiscovery(snapshotContext())

    fun isInUnprovisionedGattKeepAliveWindow(nowMs: Long): Boolean =
        stateMachine.isInUnprovisionedGattKeepAliveWindow(snapshotContext(), nowMs)

    fun onShutdownZeroFrame() {
        stateMachine.onShutdownZeroFrame()
    }

    fun onUnprovisionedModeEntered() {
        stateMachine.onUnprovisionedModeEntered()
    }

    fun onMonitorFrameAssembled(timestampMs: Long, deltaMs: Long) {
        stateMachine.onMonitorFrameAssembled(timestampMs, deltaMs)
    }

    fun onExcursionStarted(nowMs: Long) {
        stateMachine.onExcursionStarted(snapshotContext(), nowMs)
    }

    fun onSignalGapCheck(collectorState: ExcursionStateMachine.CollectorState, nowMs: Long) {
        stateMachine.onSignalGapCheck(collectorState, nowMs)
    }

    fun onNonFdcdQingpingHeard(device: BluetoothDevice, nowMs: Long) {
        runOnMain {
            devicesByMac[device.address] = device
            executeEffects(stateMachine.onNonFdcdQingpingHeard(device.address, snapshotContext(), nowMs))
        }
    }

    fun onFdcdUnprovisionedHeard(gattTarget: BluetoothDevice?, packetTimestampMs: Long, nowMs: Long) {
        runOnMain {
            if (gattTarget != null) {
                devicesByMac[gattTarget.address] = gattTarget
            }
            executeEffects(
                stateMachine.onFdcdUnprovisionedHeard(
                    mac = gattTarget?.address,
                    packetTimestampMs = packetTimestampMs,
                    ctx = snapshotContext(),
                    nowMs = nowMs
                )
            )
        }
    }

    fun triggerManualGattInspection() {
        val dev = callbacks.resolveConnectableQingpingDevice() ?: callbacks.getLastSeenBleDevice()
        if (dev != null) {
            devicesByMac[dev.address] = dev
        }
        executeEffects(
            stateMachine.triggerManualGattInspection(
                targetMac = dev?.address,
                ctx = snapshotContext(),
                nowMs = System.currentTimeMillis()
            )
        )
    }

    fun triggerImmediateKeepAlivePoke(reason: String = "manual_poke") {
        val dev = callbacks.resolveConnectableQingpingDevice() ?: callbacks.getLastSeenBleDevice()
        if (dev != null) {
            devicesByMac[dev.address] = dev
        }
        executeEffects(
            stateMachine.triggerImmediateKeepAlivePoke(
                reason = reason,
                targetMac = dev?.address,
                ctx = snapshotContext(),
                nowMs = System.currentTimeMillis()
            )
        )
    }

    fun manageGattMode(@Suppress("UNUSED_PARAMETER") effectiveMode: BleCollectionMode) {
        val dev = callbacks.resolveConnectableQingpingDevice()
        if (dev != null) {
            devicesByMac[dev.address] = dev
        }
        executeEffects(
            stateMachine.manageGattMode(
                targetMac = dev?.address,
                ctx = snapshotContext(),
                nowMs = System.currentTimeMillis()
            )
        )
    }

    fun resetSessionState() {
        executeEffects(stateMachine.resetSessionState())
    }

    fun disconnectGatt(clearOtaFlag: Boolean = true) {
        executeEffects(stateMachine.disconnectGatt(clearOtaFlag))
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == mainHandler.looper) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun snapshotContext(): GattSessionStateMachine.MonitorContext {
        val sampled = callbacks.getLastSampledFrame()
        return GattSessionStateMachine.MonitorContext(
            devConfig = callbacks.devConfig,
            isProvisionedNormalMode = sampled?.isProvisionedNormalMode,
            isBtHomeV2 = sampled?.isBtHomeV2,
            lastSampledFrameTimestampMs = sampled?.timestampMs,
            isSleepingForAbsentCompanion = callbacks.isSleepingForAbsentCompanion()
        )
    }

    private fun resolveDevice(mac: String): BluetoothDevice? =
        devicesByMac[mac]
            ?: callbacks.resolveConnectableQingpingDevice()?.takeIf { it.address == mac }
            ?: callbacks.getLastSeenBleDevice()?.takeIf { it.address == mac }

    @SuppressLint("MissingPermission")
    private fun executeEffects(effects: List<GattSessionStateMachine.Effect>) {
        for (effect in effects) {
            when (effect) {
                is GattSessionStateMachine.Effect.ConnectGatt -> openGatt(effect.sessionId, effect.mac, effect.cfgEpoch)
                is GattSessionStateMachine.Effect.CloseGatt -> closeGatt(effect.sessionId, effect.disconnectFirst)
                is GattSessionStateMachine.Effect.DiscoverServices -> {
                    if (activeSessionId == effect.sessionId) {
                        val started = runCatching { activeGatt?.discoverServices() == true }.getOrDefault(false)
                        if (!started) {
                            executeEffects(
                                stateMachine.onDisconnected(
                                    sessionId = effect.sessionId,
                                    mac = effect.mac,
                                    cfgEpoch = effect.cfgEpoch,
                                    status = BluetoothGatt.GATT_FAILURE,
                                    isSleepingForAbsentCompanion = callbacks.isSleepingForAbsentCompanion(),
                                    nowMs = System.currentTimeMillis()
                                )
                            )
                        }
                    }
                }
                GattSessionStateMachine.Effect.StopBleScan -> callbacks.stopBleScan()
                GattSessionStateMachine.Effect.StartBleScan -> callbacks.startBleScan()
                is GattSessionStateMachine.Effect.ReadInitialNonCustomChar -> {
                    if (activeSessionId == effect.sessionId) {
                        val ch = sessionChars?.initialNonCustomReads?.getOrNull(effect.index)
                        if (ch != null) {
                            runCatching { activeGatt?.readCharacteristic(ch) }
                        }
                    }
                }
                is GattSessionStateMachine.Effect.ReadFirmwareRevision -> {
                    if (activeSessionId == effect.sessionId) {
                        val ch = sessionChars?.fwRevisionRead
                        if (ch != null) {
                            runCatching { activeGatt?.readCharacteristic(ch) }
                        }
                    }
                }
                is GattSessionStateMachine.Effect.EnableCccd -> {
                    if (activeSessionId == effect.sessionId) {
                        enableCccd(activeGatt, sessionChars?.notifyFor(effect.pair))
                    }
                }
                is GattSessionStateMachine.Effect.WriteChar -> writeCharacteristic(effect)
                is GattSessionStateMachine.Effect.SaveAuthToken -> {
                    ServicePreferences.saveAuthToken(context, effect.token, effect.mac)
                }
                is GattSessionStateMachine.Effect.ScheduleTimer -> {
                    scheduleTimer(effect.kind, effect.sessionId, effect.delayMs)
                }
                is GattSessionStateMachine.Effect.CancelTimer -> cancelTimer(effect.kind)
                GattSessionStateMachine.Effect.CancelAllTimers -> cancelAllTimers()
                is GattSessionStateMachine.Effect.LogHwEvent -> {
                    callbacks.hwLogger.logEvent(effect.event, effect.fields)
                }
                is GattSessionStateMachine.Effect.AppendRawFrameLog -> callbacks.appendRawFrameLog(effect.entry)
                is GattSessionStateMachine.Effect.ReplaceDiscoveredServicesLog -> {
                    gattServicesLog.clear()
                    gattServicesLog.addAll(effect.lines)
                }
                GattSessionStateMachine.Effect.ClearDiscoveredServicesLog -> gattServicesLog.clear()
                GattSessionStateMachine.Effect.NotifyListeners -> callbacks.notifyListeners()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openGatt(sessionId: Int, mac: String, cfgEpoch: Int) {
        val device = resolveDevice(mac)
        if (device == null) {
            executeEffects(
                stateMachine.onDisconnected(
                    sessionId = sessionId,
                    mac = mac,
                    cfgEpoch = cfgEpoch,
                    status = BluetoothGatt.GATT_FAILURE,
                    isSleepingForAbsentCompanion = callbacks.isSleepingForAbsentCompanion(),
                    nowMs = System.currentTimeMillis()
                )
            )
            return
        }
        activeSessionId = sessionId
        sessionChars = null
        val gatt = device.connectGatt(
            context,
            false,
            object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    val nowMs = System.currentTimeMillis()
                    mainHandler.post {
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            executeEffects(stateMachine.onConnected(sessionId, mac, cfgEpoch, status, nowMs))
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            val isCurrent = activeGatt === gatt
                            executeEffects(
                                stateMachine.onDisconnected(
                                    sessionId = sessionId,
                                    mac = mac,
                                    cfgEpoch = cfgEpoch,
                                    status = status,
                                    isSleepingForAbsentCompanion = callbacks.isSleepingForAbsentCompanion(),
                                    nowMs = nowMs
                                )
                            )
                            if (!isCurrent) {
                                runCatching { gatt.close() }
                            }
                        }
                    }
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    val (caps, chars) = inspectDiscoveredServices(gatt, status)
                    val nowMs = System.currentTimeMillis()
                    mainHandler.post {
                        if (activeGatt !== gatt || activeSessionId != sessionId) return@post
                        sessionChars = chars
                        val savedToken = ServicePreferences.getSavedAuthToken(context, mac)
                        executeEffects(
                            stateMachine.onServicesDiscovered(
                                sessionId = sessionId,
                                caps = caps,
                                savedAuthToken = savedToken,
                                ctx = snapshotContext(),
                                nowMs = nowMs
                            )
                        )
                    }
                }

                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray,
                    status: Int
                ) {
                    val uuidStr = characteristic.uuid.toString()
                    val valueCopy = value.copyOf()
                    mainHandler.post {
                        executeEffects(stateMachine.onCharRead(sessionId, mac, uuidStr, valueCopy, status))
                    }
                }

                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
                    val uuidStr = characteristic.uuid.toString()
                    val valueCopy = value.copyOf()
                    val nowMs = System.currentTimeMillis()
                    mainHandler.post {
                        executeEffects(
                            stateMachine.onCharNotify(
                                sessionId = sessionId,
                                mac = mac,
                                charUuid = uuidStr,
                                value = valueCopy,
                                isSleepingForAbsentCompanion = callbacks.isSleepingForAbsentCompanion(),
                                nowMs = nowMs
                            )
                        )
                    }
                }
            },
            BluetoothDevice.TRANSPORT_LE
        )
        if (gatt == null) {
            activeGatt = null
            activeSessionId = -1
            sessionChars = null
            executeEffects(
                stateMachine.onDisconnected(
                    sessionId = sessionId,
                    mac = mac,
                    cfgEpoch = cfgEpoch,
                    status = BluetoothGatt.GATT_FAILURE,
                    isSleepingForAbsentCompanion = callbacks.isSleepingForAbsentCompanion(),
                    nowMs = System.currentTimeMillis()
                )
            )
            return
        }
        activeGatt = gatt
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt(sessionId: Int?, disconnectFirst: Boolean) {
        if (sessionId != null && activeSessionId != sessionId) return
        try {
            if (disconnectFirst) {
                activeGatt?.disconnect()
            }
            activeGatt?.close()
        } catch (_: Exception) {
        } finally {
            activeGatt = null
            activeSessionId = -1
            sessionChars = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableCccd(gatt: BluetoothGatt?, ch: BluetoothGattCharacteristic?) {
        if (gatt == null || ch == null) return
        try {
            gatt.setCharacteristicNotification(ch, true)
            val cccd = ch.getDescriptor(CCCD_UUID)
            if (cccd != null) {
                gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            }
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeCharacteristic(effect: GattSessionStateMachine.Effect.WriteChar) {
        val gatt = activeGatt
        if (gatt == null || activeSessionId != effect.sessionId) return
        val op = effect.op
        val ch = sessionChars?.writeFor(op.pair) ?: return
        val writeType = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        try {
            val loggedHex = if (op.redactPayload) {
                "<redacted>"
            } else {
                QingpingBleParser.toHexString(op.payload)
            }
            val rc = gatt.writeCharacteristic(ch, op.payload, writeType)
            callbacks.hwLogger.logEvent(
                "GATT_CHAR_WRITE",
                mapOf(
                    "session_id" to effect.sessionId,
                    "mac" to effect.mac,
                    "char_uuid" to ch.uuid.toString(),
                    "step" to op.stepLabel,
                    "payload_hex" to loggedHex,
                    "rc" to rc
                )
            )
        } catch (_: Exception) {
            executeEffects(stateMachine.onCharWriteFailed(effect.sessionId))
        }
    }

    private fun inspectDiscoveredServices(
        gatt: BluetoothGatt,
        status: Int
    ): Pair<GattSessionStateMachine.DiscoveredCapabilities, SessionCharacteristics> {
        val summary = mutableListOf<String>()
        val initialReads = mutableListOf<BluetoothGattCharacteristic>()
        for (svc in gatt.services) {
            val isQingpingCustom = svc.uuid.toString()
                .equals(QingpingBleParser.QINGPING_GATT_SERVICE_UUID, ignoreCase = true)
            val tag = if (isQingpingCustom) " [QINGPING CUSTOM]" else ""
            summary.add("Service: ${svc.uuid}$tag")
            for (ch in svc.characteristics) {
                val descStr = ch.descriptors.joinToString(",") { it.uuid.toString() }
                summary.add("  └─ Char: ${ch.uuid} (props=0x${Integer.toHexString(ch.properties)}, descs=[$descStr])")
                if (!isQingpingCustom && (ch.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) {
                    initialReads.add(ch)
                }
            }
        }
        val qingpingSvc = gatt.services.firstOrNull {
            it.uuid.toString().equals(QingpingBleParser.QINGPING_GATT_SERVICE_UUID, ignoreCase = true)
        }
        fun findCustomChar(vararg prefixes: String): BluetoothGattCharacteristic? =
            qingpingSvc?.characteristics?.firstOrNull { ch ->
                val u = ch.uuid.toString().lowercase(Locale.US)
                prefixes.any { p -> u.startsWith(p) }
            }
        val fwRevisionRead = gatt.services
            .asSequence()
            .flatMap { it.characteristics.asSequence() }
            .firstOrNull {
                it.uuid.toString().startsWith("00002a26", ignoreCase = true) &&
                    (it.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0
            }
        val chars = SessionCharacteristics(
            writeA = findCustomChar("00000001", "22210001"),
            notifyA = findCustomChar("00000002", "22210002"),
            writeB = findCustomChar("0000000d", "0000000f"),
            notifyB = findCustomChar("0000000e", "00000010"),
            writeC = findCustomChar("00000017"),
            notifyC = findCustomChar("00000018"),
            fwRevisionRead = fwRevisionRead,
            initialNonCustomReads = initialReads
        )
        val caps = GattSessionStateMachine.DiscoveredCapabilities(
            gattStatus = status,
            servicesCount = gatt.services.size,
            hasQingpingService = qingpingSvc != null,
            hasPairAWrite = chars.writeA != null,
            hasPairANotify = chars.notifyA != null,
            hasPairBWrite = chars.writeB != null,
            hasPairBNotify = chars.notifyB != null,
            hasPairCWrite = chars.writeC != null,
            hasPairCNotify = chars.notifyC != null,
            hasFirmwareRevisionRead = chars.fwRevisionRead != null,
            initialNonCustomReadCount = chars.initialNonCustomReads.size,
            serviceSummaryLines = summary
        )
        return caps to chars
    }

    private fun scheduleTimer(kind: GattSessionStateMachine.TimerKind, sessionId: Int, delayMs: Long) {
        cancelTimer(kind)
        val runnable = object : Runnable {
            override fun run() {
                if (timers[kind] === this) {
                    timers.remove(kind)
                }
                executeEffects(
                    stateMachine.onTimerFired(
                        kind = kind,
                        sessionId = sessionId,
                        ctx = snapshotContext(),
                        nowMs = System.currentTimeMillis()
                    )
                )
            }
        }
        timers[kind] = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelTimer(kind: GattSessionStateMachine.TimerKind) {
        timers.remove(kind)?.let { mainHandler.removeCallbacks(it) }
    }

    private fun cancelAllTimers() {
        for (runnable in timers.values) {
            mainHandler.removeCallbacks(runnable)
        }
        timers.clear()
    }

    private companion object {
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
