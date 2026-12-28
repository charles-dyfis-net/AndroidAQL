package io.github.androidaql.service

import io.github.androidaql.ble.QingpingBleParser
import java.util.Locale

/**
 * Pure Kotlin planner and frame encoder for Qingping CGDN1 GATT provisioning, keep-alive,
 * OTA upgrade, and developer script sessions. Zero Android framework dependencies.
 */
internal object QingpingGattProtocol {

    const val GATT_OP_STEP_DELAY_MS = 320L
    const val AUTH_CONFIRM_REPLY_TIMEOUT_MS = 10_000L
    const val PAIR_B_ACK_REPLY_TIMEOUT_MS = 4_000L
    const val DEFAULT_MAX_CONNECT_ATTEMPTS = 8
    const val EXPLICIT_RETRY_DELAY_MS = 2_000L
    const val EXPLICIT_PREEMPT_SETTLE_DELAY_MS = 1_000L
    const val UNPROVISIONED_KEEPALIVE_WINDOW_MS = 11L * 60_000L
    const val EXCURSION_24M_RESET_ARM_THRESHOLD_MS = 10L * 60_000L
    const val PERIODIC_24M_RESET_INTERVAL_MS = 24L * 60_000L

    data class PairAStatusNotify(
        val cmd: Int,
        val statusCode: Int
    ) {
        val isOk: Boolean get() = statusCode == 0
    }

    data class PairBStatusNotify(
        val cmd: Int,
        val statusCode: Int
    ) {
        val isOk: Boolean get() = statusCode == 0
    }

    sealed class ExpectedWriteReply {
        abstract val timeoutMs: Long

        data class PairAAuthConfirm(
            override val timeoutMs: Long = AUTH_CONFIRM_REPLY_TIMEOUT_MS
        ) : ExpectedWriteReply()

        data class PairBStatusAck(
            val cmd: Int,
            override val timeoutMs: Long = PAIR_B_ACK_REPLY_TIMEOUT_MS,
            val marksSetupAck: Boolean = false
        ) : ExpectedWriteReply()
    }

    enum class CharPair {
        PAIR_A,
        PAIR_B,
        PAIR_C
    }

    sealed class PlannedGattOp {
        object ReadFirmwareRevision : PlannedGattOp()
        data class EnableCccd(val pair: CharPair) : PlannedGattOp()
        data class WriteChar(
            val pair: CharPair,
            val payload: ByteArray,
            val stepLabel: String,
            val summaryLabel: String,
            val redactPayload: Boolean = false,
            val marksWindowReset1101: Boolean = false,
            val armsOtaWatchdogOnComplete: Boolean = false,
            val expectedReply: ExpectedWriteReply? = null,
            val marksTerminalExplicitWrite: Boolean = false
        ) : PlannedGattOp() {
            val waitsForAuthConfirmReply: Boolean
                get() = expectedReply is ExpectedWriteReply.PairAAuthConfirm
        }
        object CheckWifiAssocTimeout : PlannedGattOp()
        data class Wait(val durationMs: Long) : PlannedGattOp()
    }

    data class PlannedOtaSession(
        val ops: List<PlannedGattOp>,
        val chunkCount: Int
    )

    fun buildEpochTimeSyncCmd(epochSec: Long): ByteArray {
        val secInt = epochSec.toInt()
        return byteArrayOf(
            0x05.toByte(),
            0x09.toByte(),
            (secInt and 0xFF).toByte(),
            ((secInt ushr 8) and 0xFF).toByte(),
            ((secInt ushr 16) and 0xFF).toByte(),
            ((secInt ushr 24) and 0xFF).toByte()
        )
    }

    fun buildAuthCmd(subCmd: Int, token: ByteArray): ByteArray = ByteArray(18).apply {
        this[0] = 0x11.toByte()
        this[1] = (subCmd and 0xFF).toByte()
        System.arraycopy(token, 0, this, 2, 16)
    }

    fun scriptIncludesAuthInit(script: String): Boolean =
        script.split(';').any { it.trim().equals("a:1101", ignoreCase = true) }

    fun shouldCommitPendingPairingToken(
        pairAStatus: PairAStatusNotify?,
        hasPendingPairingToken: Boolean
    ): Boolean = hasPendingPairingToken &&
        pairAStatus != null &&
        pairAStatus.isOk &&
        (pairAStatus.cmd == 0x01 || pairAStatus.cmd == 0x02)

    fun sanitizeGattScript(script: String): String =
        script.split(';').joinToString(";") { part ->
            val trimmed = part.trim()
            if (trimmed.startsWith("b_wifi:", ignoreCase = true)) {
                val afterPrefix = trimmed.substring(7)
                val colonIdx = afterPrefix.indexOf(':')
                val ssidPart = if (colonIdx >= 0) afterPrefix.substring(0, colonIdx) else afterPrefix
                "b_wifi:$ssidPart:<redacted>"
            } else {
                part
            }
        }

    fun parsePairAStatusNotify(charPrefix: String, value: ByteArray): PairAStatusNotify? {
        if (charPrefix != "0002" || value.size < 5) return null
        if ((value[0].toInt() and 0xFF) != 0x04 || (value[1].toInt() and 0xFF) != 0xFF) return null
        val cmd = value[2].toInt() and 0xFF
        val statusCode = (value[3].toInt() and 0xFF) or ((value[4].toInt() and 0xFF) shl 8)
        return PairAStatusNotify(cmd = cmd, statusCode = statusCode)
    }

    fun parsePairBStatusNotify(charPrefix: String, value: ByteArray): PairBStatusNotify? {
        if ((charPrefix != "000e" && charPrefix != "0010") || value.size < 5) return null
        if ((value[0].toInt() and 0xFF) != 0x04 || (value[1].toInt() and 0xFF) != 0xFF) return null
        val cmd = value[2].toInt() and 0xFF
        val statusCode = (value[3].toInt() and 0xFF) or ((value[4].toInt() and 0xFF) shl 8)
        return PairBStatusNotify(cmd = cmd, statusCode = statusCode)
    }

    fun shouldRetryExplicitSessionDisconnect(
        connectedOk: Boolean,
        isOtaSession: Boolean,
        isWifiSession: Boolean,
        hasPendingOneShotScript: Boolean,
        hasWrittenTerminalCommand: Boolean,
        authRejected: Boolean,
        authTimedOut: Boolean,
        setupError: Boolean,
        connectAttempt: Int,
        maxConnectAttempts: Int
    ): Boolean {
        if (connectAttempt >= maxConnectAttempts) return false
        if (authRejected || authTimedOut || setupError) return false
        val isExplicitSession = isOtaSession || isWifiSession || hasPendingOneShotScript
        if (!isExplicitSession) return false
        if (!connectedOk) return true
        return !hasWrittenTerminalCommand
    }

    fun shouldRetryIncompleteExplicitDiscovery(
        isOtaSession: Boolean,
        isWifiSession: Boolean,
        gattStatus: Int,
        hasQingpingService: Boolean,
        hasPairAWrite: Boolean,
        hasPairBWrite: Boolean,
        connectAttempt: Int,
        maxConnectAttempts: Int,
        isOneShotScript: Boolean = false
    ): Boolean {
        if (connectAttempt >= maxConnectAttempts) return false
        if (!isOtaSession && !isWifiSession && !isOneShotScript) return false
        val missingRequiredChars = !hasQingpingService ||
            ((isOtaSession || isWifiSession) && !hasPairBWrite) ||
            (isWifiSession && !hasPairAWrite)
        return gattStatus != 0 || missingRequiredChars
    }

    fun shouldMarkSetupDiscoveryComplete(
        servicesDiscoveredOk: Boolean,
        hasRemainingNonWaitOps: Boolean,
        awaitingAuthConfirmReply: Boolean,
        authRejected: Boolean,
        authTimedOut: Boolean,
        requiresSetupWrites: Boolean = false,
        plannedSetupWriteCount: Int = 0,
        requiresSetupAck: Boolean = false,
        setupAckReceived: Boolean = false
    ): Boolean = servicesDiscoveredOk &&
        !hasRemainingNonWaitOps &&
        !awaitingAuthConfirmReply &&
        !authRejected &&
        !authTimedOut &&
        (!requiresSetupWrites || plannedSetupWriteCount > 0) &&
        (!requiresSetupAck || setupAckReceived)

    fun parseWifiAssocNotify(charPrefix: String, value: ByteArray): Boolean? {
        if (charPrefix == "000e" &&
            value.size >= 3 &&
            (value[0].toInt() and 0xFF) == 0x02 &&
            (value[1].toInt() and 0xFF) == 0x01
        ) {
            return (value[2].toInt() and 0xFF) == 0x01
        }
        return null
    }

    fun isWithinUnprovisionedKeepAliveWindow(
        strategy: AqlCollectorService.KeepAlivePayloadStrategy,
        isProvisionedNormalMode: Boolean?,
        isBtHomeV2: Boolean?,
        lastHeardMs: Long,
        nowMs: Long
    ): Boolean {
        if (strategy == AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE) return false
        if (isProvisionedNormalMode == null || isBtHomeV2 == null) return false
        if (isProvisionedNormalMode || isBtHomeV2) return false
        return lastHeardMs > 0L && (nowMs - lastHeardMs) <= UNPROVISIONED_KEEPALIVE_WINDOW_MS
    }

    fun shouldArm24mWindowResetOnExcursionStart(
        strategy: AqlCollectorService.KeepAlivePayloadStrategy,
        isProvisionedNormalMode: Boolean?,
        lastWindowReset1101Ms: Long,
        nowMs: Long
    ): Boolean =
        strategy == AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509_PLUS_24M_1101 &&
            isProvisionedNormalMode != true &&
            lastWindowReset1101Ms > 0L &&
            (nowMs - lastWindowReset1101Ms) >= EXCURSION_24M_RESET_ARM_THRESHOLD_MS

    fun shouldInitiatePeriodicGattKeepAlive(
        isOtaInFlight: Boolean,
        strategy: AqlCollectorService.KeepAlivePayloadStrategy,
        isPassiveBroadcastActive: Boolean,
        hasDevice: Boolean,
        hasActiveGatt: Boolean,
        lastHeardMs: Long,
        lastPeriodicPokeMs: Long,
        lastAutoAttemptMs: Long,
        intervalMs: Long,
        retryMs: Long,
        nowMs: Long
    ): Boolean {
        if (isOtaInFlight || strategy == AqlCollectorService.KeepAlivePayloadStrategy.NONE_PASSIVE) {
            return false
        }
        if (isPassiveBroadcastActive || !hasDevice || hasActiveGatt) return false
        val monitorRecentlyHeard = lastHeardMs > 0L && (nowMs - lastHeardMs) <= UNPROVISIONED_KEEPALIVE_WINDOW_MS
        if (!monitorRecentlyHeard) return false
        return (nowMs - lastPeriodicPokeMs) >= intervalMs && (nowMs - lastAutoAttemptMs) >= retryMs
    }

    fun planOtaSessionOps(
        otaUrl: String,
        authToken: ByteArray,
        hasPairAWrite: Boolean
    ): PlannedOtaSession {
        val ops = mutableListOf<PlannedGattOp>()
        // Pair A 11 02 (without 11 01) unlocks Pair B on a provisioned monitor without knocking 0x88 -> 0x0A.
        ops.add(PlannedGattOp.ReadFirmwareRevision)
        ops.add(PlannedGattOp.EnableCccd(CharPair.PAIR_A))
        ops.add(PlannedGattOp.EnableCccd(CharPair.PAIR_B))
        if (hasPairAWrite) {
            ops.add(
                PlannedGattOp.WriteChar(
                    pair = CharPair.PAIR_A,
                    payload = buildAuthCmd(0x02, authToken),
                    stepLabel = "ota_a_1102",
                    summaryLabel = "a:1102",
                    redactPayload = true,
                    expectedReply = ExpectedWriteReply.PairAAuthConfirm()
                )
            )
        }
        ops.add(
            PlannedGattOp.WriteChar(
                pair = CharPair.PAIR_B,
                payload = byteArrayOf(0x01, 0x08),
                stepLabel = "ota_b_0108",
                summaryLabel = "b:0108"
            )
        )
        ops.add(PlannedGattOp.Wait(2 * GATT_OP_STEP_DELAY_MS))
        val otaChunks = QingpingBleParser.encodePairBOtaUpgradeChunks(otaUrl)
        appendPairBChunks(
            ops = ops,
            chunks = otaChunks,
            stepPrefix = "ota_b_cmd3",
            summaryPrefix = "b_ota",
            redactPayload = false,
            armOtaWatchdogOnLast = true,
            marksTerminalExplicitWrite = true
        )
        return PlannedOtaSession(ops = ops, chunkCount = otaChunks.size)
    }

    sealed class WifiSessionAuthPlan {
        object BindNewToken : WifiSessionAuthPlan()
        data class UseSavedToken(val token: ByteArray) : WifiSessionAuthPlan()
        object MissingSavedTokenInProvisionedMode : WifiSessionAuthPlan()
        object UnknownMonitorMode : WifiSessionAuthPlan()
    }

    fun resolveWifiSessionAuthPlan(
        isProvisionedNormalMode: Boolean?,
        savedToken: ByteArray?
    ): WifiSessionAuthPlan = when {
        isProvisionedNormalMode == true && savedToken != null -> WifiSessionAuthPlan.UseSavedToken(savedToken)
        isProvisionedNormalMode == true -> WifiSessionAuthPlan.MissingSavedTokenInProvisionedMode
        isProvisionedNormalMode == false -> WifiSessionAuthPlan.BindNewToken
        else -> WifiSessionAuthPlan.UnknownMonitorMode
    }

    fun planWifiProvisioningOps(
        ssid: String,
        password: String,
        authToken: ByteArray,
        epochSec: Long,
        bindNewToken: Boolean = true
    ): List<PlannedGattOp> {
        val ops = mutableListOf<PlannedGattOp>()
        ops.add(PlannedGattOp.EnableCccd(CharPair.PAIR_A))
        ops.add(PlannedGattOp.EnableCccd(CharPair.PAIR_B))
        if (bindNewToken) {
            ops.add(
                PlannedGattOp.WriteChar(
                    pair = CharPair.PAIR_A,
                    payload = buildAuthCmd(0x01, authToken),
                    stepLabel = "wifi_a_1101",
                    summaryLabel = "a:1101",
                    redactPayload = true,
                    marksWindowReset1101 = true
                )
            )
            ops.add(PlannedGattOp.Wait(2 * GATT_OP_STEP_DELAY_MS))
        }
        ops.add(
            PlannedGattOp.WriteChar(
                pair = CharPair.PAIR_A,
                payload = buildAuthCmd(0x02, authToken),
                stepLabel = "wifi_a_1102",
                summaryLabel = "a:1102",
                redactPayload = true,
                expectedReply = ExpectedWriteReply.PairAAuthConfirm()
            )
        )
        ops.add(
            PlannedGattOp.WriteChar(
                pair = CharPair.PAIR_A,
                payload = buildEpochTimeSyncCmd(epochSec),
                stepLabel = "wifi_a_0509",
                summaryLabel = "a:0509"
            )
        )
        ops.add(PlannedGattOp.Wait(2 * GATT_OP_STEP_DELAY_MS))
        ops.add(
            PlannedGattOp.WriteChar(
                pair = CharPair.PAIR_B,
                payload = byteArrayOf(0x01, 0x08),
                stepLabel = "wifi_b_0108",
                summaryLabel = "b:0108"
            )
        )
        ops.add(PlannedGattOp.Wait(2 * GATT_OP_STEP_DELAY_MS))
        ops.add(
            PlannedGattOp.WriteChar(
                pair = CharPair.PAIR_B,
                payload = byteArrayOf(0x01, 0x07),
                stepLabel = "wifi_b_0107",
                summaryLabel = "b:0107"
            )
        )
        ops.add(PlannedGattOp.Wait(25 * GATT_OP_STEP_DELAY_MS))
        val wifiChunks = QingpingBleParser.encodePairBWifiCredentialsChunks(ssid, password)
        appendPairBChunks(
            ops = ops,
            chunks = wifiChunks,
            stepPrefix = "wifi_b_creds",
            summaryPrefix = "b_wifi",
            redactPayload = true,
            marksTerminalExplicitWrite = true
        )
        ops.add(PlannedGattOp.Wait(62 * GATT_OP_STEP_DELAY_MS))
        ops.add(PlannedGattOp.CheckWifiAssocTimeout)
        val histStdBytes = QingpingBleParser.fromHexString(
            QingpingBleParser.QINGPING_PAIR_B_STANDARD_HISTORY_TYPE_HEX
        )
        ops.add(
            PlannedGattOp.WriteChar(
                pair = CharPair.PAIR_B,
                payload = histStdBytes,
                stepLabel = "wifi_b_hist_std",
                summaryLabel = "b_hist_std:${QingpingBleParser.QINGPING_PAIR_B_STANDARD_HISTORY_TYPE_HEX}"
            )
        )
        ops.add(PlannedGattOp.Wait(3 * GATT_OP_STEP_DELAY_MS))
        val mqttChunks = QingpingBleParser.encodePairBMqttServerChunks(
            QingpingBleParser.QINGPING_OFFLINE_PROVISION_MQTT_SPEC
        )
        appendPairBChunks(
            ops = ops,
            chunks = mqttChunks,
            stepPrefix = "wifi_b_mqtt",
            summaryPrefix = "b_mqtt",
            expectedReplyOnLast = ExpectedWriteReply.PairBStatusAck(cmd = 0x02, marksSetupAck = true)
        )
        ops.add(PlannedGattOp.Wait(12 * GATT_OP_STEP_DELAY_MS))
        return ops
    }

    fun planOneShotScriptOps(
        script: String,
        authToken: ByteArray,
        epochSec: Long
    ): List<PlannedGattOp> {
        val steps = script.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        val usesPairB = steps.any {
            it.startsWith("b:", ignoreCase = true) ||
                it.startsWith("b_ltv:", ignoreCase = true) ||
                it.startsWith("b_wifi:", ignoreCase = true) ||
                it.startsWith("b_mqtt:", ignoreCase = true) ||
                it.startsWith("b_ota:", ignoreCase = true) ||
                it.equals("b_hist_std", ignoreCase = true)
        }
        val usesPairC = steps.any { it.startsWith("c:", ignoreCase = true) }

        val ops = mutableListOf<PlannedGattOp>()
        ops.add(PlannedGattOp.EnableCccd(CharPair.PAIR_A))
        if (usesPairB) ops.add(PlannedGattOp.EnableCccd(CharPair.PAIR_B))
        if (usesPairC) ops.add(PlannedGattOp.EnableCccd(CharPair.PAIR_C))

        for (rawStep in steps) {
            val stepLower = rawStep.lowercase(Locale.US)
            when {
                stepLower == "a:1101" -> ops.add(
                    PlannedGattOp.WriteChar(
                        pair = CharPair.PAIR_A,
                        payload = buildAuthCmd(0x01, authToken),
                        stepLabel = "script_a_1101",
                        summaryLabel = "a:1101",
                        redactPayload = true,
                        marksWindowReset1101 = true
                    )
                )
                stepLower == "a:1102" -> ops.add(
                    PlannedGattOp.WriteChar(
                        pair = CharPair.PAIR_A,
                        payload = buildAuthCmd(0x02, authToken),
                        stepLabel = "script_a_1102",
                        summaryLabel = "a:1102",
                        redactPayload = true
                    )
                )
                stepLower == "a:0509" -> ops.add(
                    PlannedGattOp.WriteChar(
                        pair = CharPair.PAIR_A,
                        payload = buildEpochTimeSyncCmd(epochSec),
                        stepLabel = "script_a_0509",
                        summaryLabel = "a:0509"
                    )
                )
                stepLower.startsWith("a:") -> {
                    val bytes = QingpingBleParser.fromHexString(rawStep.substring(2).trim())
                    ops.add(
                        PlannedGattOp.WriteChar(
                            pair = CharPair.PAIR_A,
                            payload = bytes,
                            stepLabel = "script_a_hex",
                            summaryLabel = "a:${QingpingBleParser.toHexString(bytes)}"
                        )
                    )
                }
                stepLower.startsWith("b:") -> {
                    val bytes = QingpingBleParser.fromHexString(rawStep.substring(2).trim())
                    ops.add(
                        PlannedGattOp.WriteChar(
                            pair = CharPair.PAIR_B,
                            payload = bytes,
                            stepLabel = "script_b_hex",
                            summaryLabel = "b:${QingpingBleParser.toHexString(bytes)}"
                        )
                    )
                }
                stepLower.startsWith("c:") -> {
                    val bytes = QingpingBleParser.fromHexString(rawStep.substring(2).trim())
                    ops.add(
                        PlannedGattOp.WriteChar(
                            pair = CharPair.PAIR_C,
                            payload = bytes,
                            stepLabel = "script_c_hex",
                            summaryLabel = "c:${QingpingBleParser.toHexString(bytes)}"
                        )
                    )
                }
                stepLower.startsWith("b_ltv:") -> {
                    val rest = rawStep.substring(6)
                    val colonIdx = rest.indexOf(':')
                    if (colonIdx > 0) {
                        val typeInt = rest.substring(0, colonIdx).trim().toIntOrNull()
                        val asciiPayload = rest.substring(colonIdx + 1)
                        if (typeInt != null) {
                            val chunks = QingpingBleParser.encodeGattLtvChunks(
                                type = typeInt,
                                payload = asciiPayload.toByteArray(Charsets.UTF_8)
                            )
                            appendPairBChunks(ops, chunks, "script_b_ltv_$typeInt", "b_ltv:$typeInt")
                        }
                    }
                }
                stepLower.startsWith("b_wifi:") -> {
                    val rest = rawStep.substring(7)
                    val colonIdx = rest.indexOf(':')
                    if (colonIdx >= 0) {
                        val chunks = QingpingBleParser.encodePairBWifiCredentialsChunks(
                            rest.substring(0, colonIdx),
                            rest.substring(colonIdx + 1)
                        )
                        appendPairBChunks(ops, chunks, "script_b_wifi", "b_wifi", redactPayload = true)
                    }
                }
                stepLower == "b_hist_std" -> {
                    val bytes = QingpingBleParser.fromHexString(
                        QingpingBleParser.QINGPING_PAIR_B_STANDARD_HISTORY_TYPE_HEX
                    )
                    ops.add(
                        PlannedGattOp.WriteChar(
                            pair = CharPair.PAIR_B,
                            payload = bytes,
                            stepLabel = "script_b_hist_std",
                            summaryLabel = "b_hist_std:${QingpingBleParser.QINGPING_PAIR_B_STANDARD_HISTORY_TYPE_HEX}"
                        )
                    )
                }
                stepLower.startsWith("b_mqtt:") -> {
                    val chunks = QingpingBleParser.encodePairBMqttServerChunks(rawStep.substring(7))
                    appendPairBChunks(ops, chunks, "script_b_mqtt", "b_mqtt")
                }
                stepLower.startsWith("b_ota:") -> {
                    val otaUrl = rawStep.substring(6).trim()
                    if (otaUrl.isNotEmpty()) {
                        val chunks = QingpingBleParser.encodePairBOtaUpgradeChunks(otaUrl)
                        appendPairBChunks(ops, chunks, "script_b_ota", "b_ota")
                    }
                }
                stepLower.startsWith("wait:") -> {
                    val waitMs = rawStep.substring(5).trim().toLongOrNull() ?: GATT_OP_STEP_DELAY_MS
                    val ticks = (waitMs / GATT_OP_STEP_DELAY_MS).coerceAtLeast(1L)
                    ops.add(PlannedGattOp.Wait(ticks * GATT_OP_STEP_DELAY_MS))
                }
            }
        }
        return ops
    }

    fun planAutoOfflineSetupOps(
        authToken: ByteArray,
        epochSec: Long,
        hasPairBWrite: Boolean
    ): List<PlannedGattOp> {
        val ops = mutableListOf<PlannedGattOp>()
        ops.add(PlannedGattOp.EnableCccd(CharPair.PAIR_A))
        ops.add(PlannedGattOp.EnableCccd(CharPair.PAIR_B))
        ops.add(
            PlannedGattOp.WriteChar(
                pair = CharPair.PAIR_A,
                payload = buildAuthCmd(0x01, authToken),
                stepLabel = "auto_offline_1101",
                summaryLabel = "1101",
                redactPayload = true,
                marksWindowReset1101 = true
            )
        )
        ops.add(
            PlannedGattOp.WriteChar(
                pair = CharPair.PAIR_A,
                payload = buildAuthCmd(0x02, authToken),
                stepLabel = "auto_offline_1102",
                summaryLabel = "1102",
                redactPayload = true,
                expectedReply = ExpectedWriteReply.PairAAuthConfirm()
            )
        )
        val syncPayload = buildEpochTimeSyncCmd(epochSec)
        ops.add(
            PlannedGattOp.WriteChar(
                pair = CharPair.PAIR_A,
                payload = syncPayload,
                stepLabel = "auto_offline_0509",
                summaryLabel = QingpingBleParser.toHexString(syncPayload)
            )
        )
        if (hasPairBWrite) {
            ops.add(
                PlannedGattOp.WriteChar(
                    pair = CharPair.PAIR_B,
                    payload = byteArrayOf(0x01, 0x08),
                    stepLabel = "auto_offline_b_0108",
                    summaryLabel = "b:0108"
                )
            )
            val mqttChunks = QingpingBleParser.encodePairBMqttServerChunks(
                QingpingBleParser.QINGPING_OFFLINE_PROVISION_MQTT_SPEC
            )
            appendPairBChunks(
                ops = ops,
                chunks = mqttChunks,
                stepPrefix = "auto_offline_b_mqtt",
                summaryPrefix = "b_mqtt",
                expectedReplyOnLast = ExpectedWriteReply.PairBStatusAck(cmd = 0x02, marksSetupAck = true)
            )
            // Wait ~3.8s (+800ms drain tail = ~4.6s) for 04 FF 02 00 00 ACK & 0x8A->0x88 transition
            ops.add(PlannedGattOp.Wait(12 * GATT_OP_STEP_DELAY_MS))
        }
        return ops
    }

    fun planPeriodicKeepAliveOps(
        strategy: AqlCollectorService.KeepAlivePayloadStrategy,
        authToken: ByteArray,
        epochSec: Long,
        lastWindowReset1101Ms: Long,
        nowMs: Long
    ): List<PlannedGattOp> {
        val allow24m1101 = strategy == AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509_PLUS_24M_1101
        val due24m1101 = allow24m1101 &&
            lastWindowReset1101Ms > 0L &&
            (nowMs - lastWindowReset1101Ms) >= PERIODIC_24M_RESET_INTERVAL_MS
        val shouldSend1101 = due24m1101
        val shouldSend1102 = shouldSend1101
        val shouldSend0509 = shouldSend1101 ||
            strategy == AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509 ||
            strategy == AqlCollectorService.KeepAlivePayloadStrategy.TIME_SYNC_0509_PLUS_24M_1101
        if (!shouldSend1101 && !shouldSend1102 && !shouldSend0509) {
            return emptyList()
        }
        val ops = mutableListOf<PlannedGattOp>()
        ops.add(PlannedGattOp.EnableCccd(CharPair.PAIR_A))
        if (shouldSend1101) {
            ops.add(
                PlannedGattOp.WriteChar(
                    pair = CharPair.PAIR_A,
                    payload = buildAuthCmd(0x01, authToken),
                    stepLabel = "periodic_24m_bond_1101",
                    summaryLabel = "1101",
                    redactPayload = true,
                    marksWindowReset1101 = true
                )
            )
        }
        if (shouldSend1102) {
            ops.add(
                PlannedGattOp.WriteChar(
                    pair = CharPair.PAIR_A,
                    payload = buildAuthCmd(0x02, authToken),
                    stepLabel = "auth_confirm_1102",
                    summaryLabel = "1102",
                    redactPayload = true,
                    expectedReply = ExpectedWriteReply.PairAAuthConfirm()
                )
            )
        }
        if (shouldSend0509) {
            val syncPayload = buildEpochTimeSyncCmd(epochSec)
            ops.add(
                PlannedGattOp.WriteChar(
                    pair = CharPair.PAIR_A,
                    payload = syncPayload,
                    stepLabel = "rtc_time_sync_0509",
                    summaryLabel = QingpingBleParser.toHexString(syncPayload)
                )
            )
        }
        return ops
    }

    private fun appendPairBChunks(
        ops: MutableList<PlannedGattOp>,
        chunks: List<ByteArray>,
        stepPrefix: String,
        summaryPrefix: String,
        redactPayload: Boolean = false,
        armOtaWatchdogOnLast: Boolean = false,
        marksTerminalExplicitWrite: Boolean = false,
        expectedReplyOnLast: ExpectedWriteReply? = null
    ) {
        chunks.forEachIndexed { idx, chunk ->
            val isLast = idx == chunks.lastIndex
            val chunkSummary = if (redactPayload) {
                "$summaryPrefix[$idx]:<redacted>"
            } else {
                "$summaryPrefix[$idx]:${QingpingBleParser.toHexString(chunk)}"
            }
            ops.add(
                PlannedGattOp.WriteChar(
                    pair = CharPair.PAIR_B,
                    payload = chunk,
                    stepLabel = "${stepPrefix}_c$idx",
                    summaryLabel = chunkSummary,
                    redactPayload = redactPayload,
                    armsOtaWatchdogOnComplete = armOtaWatchdogOnLast && isLast,
                    expectedReply = if (isLast) expectedReplyOnLast else null,
                    marksTerminalExplicitWrite = marksTerminalExplicitWrite
                )
            )
        }
    }
}
