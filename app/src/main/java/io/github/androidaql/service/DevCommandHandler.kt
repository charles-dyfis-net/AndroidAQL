package io.github.androidaql.service

import android.content.Context
import android.content.Intent
import io.github.androidaql.ble.QingpingBleParser
import io.github.androidaql.util.HardwareDiagnosticLogger
import java.io.File
import java.time.LocalDate
import java.util.Locale

/**
 * Lazy-instantiated handler for authorized `ACTION_DEV_COMMAND` intents (ADB keep-alive tuning,
 * OTA/Wi-Fi provisioning commands, one-shot GATT scripts, and debug XLSX live playback).
 */
internal class DevCommandHandler(
    private val context: Context,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        val devConfig: AqlCollectorService.DevKeepAliveConfig
        val lastSampledFrame: QingpingBleParser.DecodedQingpingFrame?
        val hwLogger: HardwareDiagnosticLogger
        fun seedDemoHistoryCalendar(anchorDate: LocalDate = LocalDate.now(), preserveExistingUserState: Boolean): LocalDate
        fun setFakeWifiSsidOverride(ssid: String?)
        fun logDeveloperNote(note: String)
        fun updateDevKeepAliveConfig(
            strategy: AqlCollectorService.KeepAlivePayloadStrategy,
            intervalSec: Int,
            retryCooldownSec: Int,
            triggerOnFe95Adv: Boolean,
            deduplicateFdcdTrace: Boolean,
            reason: String
        )
        fun queueOtaUpgrade(url: String)
        fun queueWifiCredentials(ssid: String, password: String)
        fun queueOneShotGattScript(script: String)
        fun triggerImmediateKeepAlivePoke(reason: String)
        fun stopDemoStream()
        fun startLivePlaybackFromXlsx(
            file: File,
            startOffsetSec: Long,
            intervalMs: Long,
            titleOverride: String?,
            importPriorNotes: Boolean,
            clearExistingTrips: Boolean
        ): Boolean
        fun appendRawFrameLog(entry: String)
        fun setGattStatusText(status: String)
        fun notifyListeners()
    }

    fun handleDevCommandIntent(intent: Intent) {
        val devConfig = callbacks.devConfig
        val hwLogger = callbacks.hwLogger

        if (intent.getBooleanExtra("backfill_demo_history", false)) {
            callbacks.seedDemoHistoryCalendar(preserveExistingUserState = true)
            callbacks.notifyListeners()
        }
        if (intent.hasExtra("fake_wifi_ssid")) {
            callbacks.setFakeWifiSsidOverride(intent.getStringExtra("fake_wifi_ssid"))
        }
        intent.getStringExtra("note")?.let { callbacks.logDeveloperNote(it) }
        val hasCfgChange = intent.hasExtra("strategy") ||
            intent.hasExtra("interval_sec") ||
            intent.hasExtra("retry_sec") ||
            intent.hasExtra("trig_fe95") ||
            intent.hasExtra("dedup_fdcd")
        if (hasCfgChange) {
            val strat = intent.getStringExtra("strategy")?.let {
                AqlCollectorService.KeepAlivePayloadStrategy.fromId(it)
            } ?: devConfig.strategy
            val intSec = intent.getIntExtra("interval_sec", devConfig.intervalSec)
            val retrySec = intent.getIntExtra("retry_sec", devConfig.retryCooldownSec)
            val trigFe95 = intent.getBooleanExtra("trig_fe95", devConfig.triggerOnFe95Adv)
            val dedup = intent.getBooleanExtra("dedup_fdcd", devConfig.deduplicateFdcdTrace)
            callbacks.updateDevKeepAliveConfig(
                strategy = strat,
                intervalSec = intSec,
                retryCooldownSec = retrySec,
                triggerOnFe95Adv = trigFe95,
                deduplicateFdcdTrace = dedup,
                reason = "adb_intent"
            )
        }

        val currentCfg = callbacks.devConfig
        val explicitOtaUrl = intent.getStringExtra("ota_url")?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitOtaUrl != null) {
            val utf8Len = explicitOtaUrl.toByteArray(Charsets.UTF_8).size
            if (!QingpingBleParser.isValidPairBOtaUrl(explicitOtaUrl)) {
                hwLogger.logEvent(
                    "DEV_OTA_REFUSED",
                    mapOf(
                        "cfg_epoch" to currentCfg.configEpoch,
                        "reason" to "invalid_or_oversized_url",
                        "utf8_len" to utf8Len
                    )
                )
                val msg = "OTA refused: URL UTF-8 length ($utf8Len B) must be 1..${QingpingBleParser.MAX_PAIR_B_STRING_UTF8_BYTES} bytes"
                callbacks.setGattStatusText(msg)
                callbacks.appendRawFrameLog(msg)
                callbacks.notifyListeners()
                return
            }
            val forceOta = intent.getBooleanExtra("force_ota", false)
            val frame = callbacks.lastSampledFrame
            val nowMs = System.currentTimeMillis()
            val recent0x88Online = frame != null &&
                frame.isProvisionedNormalMode &&
                (nowMs - frame.timestampMs) <= 120_000L
            if (!recent0x88Online && !forceOta) {
                val frameCtrl = frame?.let { String.format(Locale.US, "0x%02X", it.frameControl) } ?: "none"
                val ageSec = frame?.let { (nowMs - it.timestampMs) / 1000L } ?: -1L
                hwLogger.logEvent(
                    "DEV_OTA_REFUSED",
                    mapOf(
                        "cfg_epoch" to currentCfg.configEpoch,
                        "reason" to "not_in_0x88_mode",
                        "last_frame_ctrl" to frameCtrl,
                        "last_frame_age_sec" to ageSec
                    )
                )
                val msg = "OTA refused: monitor not online in 0x88 Wi-Fi mode (last=$frameCtrl, age=${ageSec}s; pass --force-ota to override)"
                callbacks.setGattStatusText(msg)
                callbacks.appendRawFrameLog(msg)
                callbacks.notifyListeners()
                return
            }
            callbacks.queueOtaUpgrade(explicitOtaUrl)
            hwLogger.logEvent(
                "DEV_OTA_QUEUED",
                mapOf(
                    "cfg_epoch" to currentCfg.configEpoch,
                    "url" to explicitOtaUrl,
                    "utf8_len" to utf8Len,
                    "force_ota" to forceOta
                )
            )
            callbacks.appendRawFrameLog("DEV OTA queued (Pair A 1102 auth + Pair B cmd 3): $explicitOtaUrl")
            callbacks.triggerImmediateKeepAlivePoke("adb_ota_upgrade")
            return
        }

        val wifiSsid = intent.getStringExtra("wifi_ssid")?.takeIf { it.isNotEmpty() }
        if (wifiSsid != null) {
            val wifiPassword = intent.getStringExtra("wifi_password") ?: ""
            if (!QingpingBleParser.isValidPairBWifiCredentials(wifiSsid, wifiPassword)) {
                hwLogger.logEvent(
                    "DEV_WIFI_CONFIG_REFUSED",
                    mapOf(
                        "cfg_epoch" to currentCfg.configEpoch,
                        "ssid" to wifiSsid,
                        "reason" to "invalid_or_oversized_credentials"
                    )
                )
                val msg = "Wi-Fi config refused: SSID must be non-blank and quoted credential pair <= ${QingpingBleParser.MAX_PAIR_B_STRING_UTF8_BYTES} UTF-8 bytes"
                callbacks.setGattStatusText(msg)
                callbacks.appendRawFrameLog(msg)
                callbacks.notifyListeners()
                return
            }
            callbacks.queueWifiCredentials(wifiSsid, wifiPassword)
            hwLogger.logEvent(
                "DEV_WIFI_CONFIG_QUEUED",
                mapOf(
                    "cfg_epoch" to currentCfg.configEpoch,
                    "ssid" to wifiSsid,
                    "password_len" to wifiPassword.length
                )
            )
            callbacks.appendRawFrameLog("DEV WIFI queued for SSID=$wifiSsid (credentials redacted)")
            callbacks.triggerImmediateKeepAlivePoke("adb_wifi_config")
            return
        }

        val gattScript = intent.getStringExtra("gatt_script")?.trim()?.takeIf { it.isNotEmpty() }
        if (gattScript != null) {
            callbacks.queueOneShotGattScript(gattScript)
            val sanitizedScript = gattScript.split(';').joinToString(";") { part ->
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
            hwLogger.logEvent(
                "DEV_GATT_SCRIPT_QUEUED",
                mapOf(
                    "cfg_epoch" to currentCfg.configEpoch,
                    "script" to sanitizedScript
                )
            )
            callbacks.appendRawFrameLog("DEV SCRIPT queued: $sanitizedScript")
        }
        if (intent.getBooleanExtra("poke_now", false) || gattScript != null) {
            callbacks.triggerImmediateKeepAlivePoke(if (gattScript != null) "adb_gatt_script" else "adb_intent_poke")
        }
        if (AqlCollectorService.isDebugBuild(context)) {
            if (intent.getBooleanExtra("demo_playback_stop", false)) {
                callbacks.stopDemoStream()
            }
            val playbackXlsxPath = intent.getStringExtra("demo_playback_xlsx")?.trim()?.takeIf { it.isNotEmpty() }
            if (playbackXlsxPath != null) {
                val file = resolveFileInsideDir(context.filesDir, playbackXlsxPath)
                if (file != null) {
                    val offsetSec = parseIntentLongExtra(intent, "demo_playback_offset_sec", 0L)
                    val intervalMs = parseIntentLongExtra(intent, "demo_playback_interval_ms", 2_000L)
                    val titleOverride = intent.getStringExtra("demo_playback_title")
                    val importPriorNotes = intent.getBooleanExtra("demo_playback_import_prior_notes", false)
                    val clearExisting = intent.getBooleanExtra("demo_playback_clear_existing", false)
                    callbacks.startLivePlaybackFromXlsx(
                        file = file,
                        startOffsetSec = offsetSec,
                        intervalMs = intervalMs,
                        titleOverride = titleOverride,
                        importPriorNotes = importPriorNotes,
                        clearExistingTrips = clearExisting
                    )
                }
            }
        }
    }

    private fun parseIntentLongExtra(intent: Intent, key: String, defaultValue: Long): Long {
        val raw = intent.extras?.get(key) ?: return defaultValue
        return when (raw) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull() ?: defaultValue
            else -> defaultValue
        }
    }

    companion object {
        internal fun resolveFileInsideDir(baseDir: File, relativePath: String): File? {
            val trimmed = relativePath.trim()
            if (trimmed.isEmpty() || File(trimmed).isAbsolute) return null
            return runCatching {
                val baseCanon = baseDir.canonicalFile
                val candidate = File(baseCanon, trimmed).canonicalFile
                val prefix = baseCanon.path.trimEnd(File.separatorChar) + File.separatorChar
                if (candidate.path.startsWith(prefix)) candidate else null
            }.getOrNull()
        }
    }
}
