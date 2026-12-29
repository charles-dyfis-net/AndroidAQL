package io.github.androidaql.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import io.github.androidaql.BuildConfig
import io.github.androidaql.R
import io.github.androidaql.ble.BleIdentifierMode
import io.github.androidaql.ble.QingpingBleParser
import io.github.androidaql.ble.QingpingFrameAssembler
import io.github.androidaql.engine.AlertEvaluator
import io.github.androidaql.engine.ExcursionStateMachine
import io.github.androidaql.engine.GpsMovementFilter
import io.github.androidaql.engine.RollingAverageTracker
import io.github.androidaql.engine.StepMovementEstimator
import io.github.androidaql.export.XlsxImporter
import io.github.androidaql.storage.AqlRingBufferStore
import io.github.androidaql.storage.BleCollectionMode
import io.github.androidaql.storage.DailySummaryEngine
import io.github.androidaql.storage.KnownPlace
import io.github.androidaql.storage.MetadataDatabase
import io.github.androidaql.util.HardwareDiagnosticLogger
import java.io.File
import java.io.InputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Locale

/**
 * Foreground Service managing:
 * 1. Passive 0xFDCD / BTHome v2 BLE scanning + Qingping TLV frame assembly
 * 2. Two-mode BLE / GATT lifecycle (`PASSIVE_ONLY`, `PERIODIC_GATT_KEEPALIVE`)
 * 3. Event-driven Saved Wi-Fi Place detection via `ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO)`
 * 4. Strictly BLE-gated GPS movement speed/accuracy collection (coordinate-free by default)
 * 5. O(1) writes into `.aqlring` binary ring buffer + in-place stateful alert notifications
 */
class AqlCollectorService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): AqlCollectorService = this@AqlCollectorService
    }

    enum class KeepAlivePayloadStrategy(
        val id: String,
        @param:StringRes val shortLabelRes: Int,
        @param:StringRes val settingsDescriptionRes: Int,
        @param:StringRes val statusBadgeRes: Int
    ) {
        AUTO_OFFLINE_SETUP(
            id = "AUTO_OFFLINE_SETUP",
            shortLabelRes = R.string.dev_keep_alive_short_auto_offline_setup,
            settingsDescriptionRes = R.string.settings_keep_alive_desc_auto_offline_setup,
            statusBadgeRes = R.string.keep_alive_badge_auto_offline_setup
        ),
        TIME_SYNC_0509_PLUS_24M_1101(
            id = "0509_24M_1101",
            shortLabelRes = R.string.dev_keep_alive_short_0509_24m_1101,
            settingsDescriptionRes = R.string.dev_settings_keep_alive_desc_0509_24m_1101,
            statusBadgeRes = R.string.dev_keep_alive_badge_0509_24m_1101
        ),
        TIME_SYNC_0509(
            id = "0509_ONLY",
            shortLabelRes = R.string.dev_keep_alive_short_0509_only,
            settingsDescriptionRes = R.string.dev_settings_keep_alive_desc_0509_only,
            statusBadgeRes = R.string.dev_keep_alive_badge_0509_only
        ),
        NONE_PASSIVE(
            id = "NONE_PASSIVE",
            shortLabelRes = R.string.dev_keep_alive_short_none_passive,
            settingsDescriptionRes = R.string.settings_keep_alive_desc_none_passive,
            statusBadgeRes = R.string.keep_alive_badge_none_passive
        );

        fun getShortLabel(context: Context): String =
            context.getString(shortLabelRes)

        fun getSettingsDescription(context: Context): String =
            context.getString(settingsDescriptionRes)

        fun getStatusBadge(context: Context): String =
            context.getString(statusBadgeRes)

        companion object {
            val userAccessibleStrategies: List<KeepAlivePayloadStrategy> = listOf(
                AUTO_OFFLINE_SETUP,
                NONE_PASSIVE
            )

            fun fromId(id: String?): KeepAlivePayloadStrategy {
                if (id.equals("AUTO_EXCURSION_1101", ignoreCase = true)) {
                    return AUTO_OFFLINE_SETUP
                }
                return entries.firstOrNull {
                    it.id.equals(id, ignoreCase = true) || it.name.equals(id, ignoreCase = true)
                } ?: AUTO_OFFLINE_SETUP
            }
        }
    }

    enum class BatteryScanProfile(val id: String) {
        BATTERY_SAVER("BATTERY_SAVER"),
        BALANCED("BALANCED"),
        MAX_SAMPLES("MAX_SAMPLES");

        companion object {
            fun fromId(id: String?, legacyPreferMaxSamples: Boolean = false): BatteryScanProfile {
                val trimmed = id?.trim()
                if (!trimmed.isNullOrEmpty()) {
                    entries.firstOrNull {
                        it.id.equals(trimmed, ignoreCase = true) || it.name.equals(trimmed, ignoreCase = true)
                    }?.let { return it }
                }
                return if (legacyPreferMaxSamples) MAX_SAMPLES else BALANCED
            }
        }
    }

    data class DevKeepAliveConfig(
        val configEpoch: Int = 1,
        val strategy: KeepAlivePayloadStrategy = KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP,
        val intervalSec: Int = 210,
        val retryCooldownSec: Int = 15,
        val triggerOnFe95Adv: Boolean = true,
        val deduplicateFdcdTrace: Boolean = true
    ) {
        fun toLogMap(): Map<String, Any?> = mapOf(
            "cfg_epoch" to configEpoch,
            "strategy" to strategy.id,
            "interval_sec" to intervalSec,
            "retry_sec" to retryCooldownSec,
            "trig_fe95" to triggerOnFe95Adv,
            "dedup_fdcd" to deduplicateFdcdTrace
        )
    }

    data class LiveTelemetrySnapshot(
        val collectorState: ExcursionStateMachine.CollectorState,
        val effectiveBleMode: BleCollectionMode,
        val userExcursionBleMode: BleCollectionMode,
        val strictFdcdFilterEnabled: Boolean,
        val devConfig: DevKeepAliveConfig,
        val connectedWifiSsid: String?,
        val connectedWifiBssid: String?,
        val matchedKnownPlace: KnownPlace?,
        val hasConfiguredKnownPlaces: Boolean = true,
        val activeExcursionId: Long?,
        val lastFrame: QingpingBleParser.DecodedQingpingFrame?,
        val interPacketDeltaMs: Long?,
        val mergedCo2Ppm: Int,
        val mergedPm25Ugm3: Int,
        val mergedPm10Ugm3: Int,
        val mergedTempC: Float,
        val mergedHumidityPct: Float,
        val mergedBatteryPct: Int,
        val isGpsActive: Boolean,
        val isStepSensorActive: Boolean,
        val currentSpeedMps: Float?,
        val currentSpeedSource: StepMovementEstimator.SpeedSource,
        val currentGpsAccuracyM: Float?,
        val gattConnectionStatus: String,
        val gattDiscoveredServicesLog: List<String>,
        val recentRawFramesLog: List<String>,
        val isPendingWifiLossDebounce: Boolean = false,
        val hasLocationForegroundCapability: Boolean = true,
        val wifiIdentityAccessState: ExcursionStateMachine.WifiIdentityAccessState =
            ExcursionStateMachine.WifiIdentityAccessState.AVAILABLE
    )

    data class WifiNetworkIdentity(
        val ssid: String?,
        val bssid: String?,
        val isIdentityRedacted: Boolean
    )

    data class ResolvedWifiContext(
        val isWifiConnected: Boolean,
        val ssid: String?,
        val bssid: String?,
        val wifiIdentityAccessState: ExcursionStateMachine.WifiIdentityAccessState
    )

    data class ActiveLinkableMonitor(
        val bleAddress: String,
        val displayName: String?
    )

    data class StatusNotificationKey(
        val title: String,
        val body: String,
        val hasActiveExcursion: Boolean,
        val showRequestBackgroundLocationAction: Boolean = false,
        val expandedBody: String? = null,
        val subText: String? = null
    )

    data class CompanionIdleSleepInput(
        val hasLinkedCompanionDevice: Boolean,
        val collectorState: ExcursionStateMachine.CollectorState,
        val hasActiveExcursion: Boolean,
        val hasPendingBlipCleanup: Boolean,
        val hasBoundUiClients: Boolean,
        val isDemoStreamRunning: Boolean,
        val isOtaUpgradeInFlight: Boolean,
        val hasActiveGattSession: Boolean,
        val isInUnprovisionedGattKeepAliveWindow: Boolean,
        val isManualExcursionOverride: Boolean,
        val nowMs: Long,
        val idleOutOfRangeSinceMs: Long?,
        val lastUiUnbindMs: Long,
        val serviceStartedAtMs: Long,
        val lastCompanionAppearedMs: Long,
        val companionDisappearedAtMs: Long?,
        val lastLiveBleHeardMs: Long
    )

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val rawFrameTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
    private val tripDefaultTitleFormatter = DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.US)

    lateinit var metadataDb: MetadataDatabase
        private set
    lateinit var ringStore: AqlRingBufferStore
        private set
    lateinit var hwLogger: HardwareDiagnosticLogger
        private set
    private lateinit var hotUiPrefsCache: HotUiPrefsCache
    private lateinit var wifiContextResolver: WifiContextResolver
    private lateinit var movementCollector: MovementCollector
    private lateinit var notificationManager: ServiceNotificationManager
    private lateinit var bleScanController: BleScanController
    private lateinit var gattSessionController: GattSessionController

    val stateMachine = ExcursionStateMachine()
    val alertEvaluator = AlertEvaluator()
    val gpsMovementFilter = GpsMovementFilter()
    val stepMovementEstimator = StepMovementEstimator()
    private val rollingAverageTracker = RollingAverageTracker()
    private var lastFinalizedLocalDate: LocalDate? = null
    private val frameAssembler = QingpingFrameAssembler()

    val strictFdcdFilterEnabled: Boolean
        get() = if (::bleScanController.isInitialized) bleScanController.strictFdcdFilterEnabled else true

    private var boundClientCount: Int = 0
    private var lastUiUnbindMs: Long = 0L
    private var serviceStartedAtMs: Long = 0L
    private var idleOutOfRangeSinceMs: Long? = null
    private var lastCompanionAppearedMs: Long = 0L
    private var companionDisappearedAtMs: Long? = null
    private var hasLinkedCompanionDevice: Boolean = false
    @Volatile private var isSleepingForAbsentCompanion: Boolean = false
    @Volatile private var isUserStopping: Boolean = false
    private var isWatchdogScheduled: Boolean = false
    @Volatile private var lastLiveTelemetryBleAddress: String? = null
    @Volatile private var lastLiveTelemetryDeviceName: String? = null
    @Volatile private var lastLiveTelemetryBleMs: Long = 0L
    private var lastRealBleHeardMs: Long = 0L
    private var isPassiveBroadcastConfirmed: Boolean = false
    private var isExternalPowerConnected: Boolean = false
    private var isPowerReceiverRegistered: Boolean = false
    private var isScreenOnReceiverRegistered: Boolean = false
    private var batteryScanProfile: BatteryScanProfile = BatteryScanProfile.BALANCED

    private val powerConnectionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val plugged = when (intent?.action) {
                Intent.ACTION_POWER_CONNECTED -> true
                Intent.ACTION_POWER_DISCONNECTED -> false
                else -> return
            }
            if (isExternalPowerConnected != plugged) {
                isExternalPowerConnected = plugged
                bleScanController.syncBleScanModeIfNeeded()
            }
        }
    }

    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_ON) return
            notificationManager.onScreenOn()
        }
    }

    var devConfig: DevKeepAliveConfig = DevKeepAliveConfig()
        private set
    private var lastLoggedFdcdRawHex: String = ""
    private var lastLoggedFdcdTsMs: Long = 0L
    private var skippedFdcdRepeatCount: Int = 0
    private var prevDecodedFrameCtrl: Int = -1

    private var powerManager: PowerManager? = null
    val fakeWifiSsidOverride: String?
        get() = if (::wifiContextResolver.isInitialized) wifiContextResolver.fakeWifiSsidOverride else null
    @Volatile private var hasLocationForegroundCapability: Boolean = false
    private var lastLoggedLocationFgsFallbackReason: String? = null
    private var abortedForIncompatibleStorage: Boolean = false

    private var activeExcursionId: Long? = null
    private var activeExcursionLatestSampleEpochSec: Long = 0L
    private var lastPersistedExcursionEndId: Long? = null
    private var lastPersistedExcursionEndEpochSec: Long = 0L
    private var pendingBlipCleanupAfterEpochSec: Long? = null
    private var lastSampledFrame: QingpingBleParser.DecodedQingpingFrame? = null
    private var lastInterPacketDeltaMs: Long? = null
    private var latestCo2Ppm: Int = 0
    private var latestPm25Ugm3: Int = 0
    private var latestPm10Ugm3: Int = 0
    private var latestTempC: Float = 0f
    private var latestHumidityPct: Float = 0f
    private var latestBatteryPct: Int = 255

    private val rawFrameHistory = ArrayDeque<String>(40)
    private val listeners = mutableSetOf<(LiveTelemetrySnapshot) -> Unit>()
    private val userStopListeners = mutableSetOf<() -> Unit>()
    private var demoSeederInstance: DemoReplayAndSeeder? = null

    val isDemoStreamRunning: Boolean
        get() = demoSeederInstance?.isDemoStreamRunning == true
    private val isDemoReplayContextOverrideActive: Boolean
        get() = demoSeederInstance?.isDemoReplayContextOverrideActive == true
    private val demoReplayForceOutsidePlace: Boolean
        get() = demoSeederInstance?.demoReplayForceOutsidePlace == true
    private val demoReplaySpeedMps: Float?
        get() = demoSeederInstance?.demoReplaySpeedMps
    private val demoReplayGpsAccuracyM: Float?
        get() = demoSeederInstance?.demoReplayGpsAccuracyM
    private val demoReplaySpeedSource: StepMovementEstimator.SpeedSource?
        get() = demoSeederInstance?.demoReplaySpeedSource
    private val demoReplayIsLocationActive: Boolean
        get() = demoSeederInstance?.demoReplayIsLocationActive == true
    private val demoReplayIsStepSensorActive: Boolean
        get() = demoSeederInstance?.demoReplayIsStepSensorActive == true

    private fun getOrCreateDemoSeeder(): DemoReplayAndSeeder {
        demoSeederInstance?.let { return it }
        return DemoReplayAndSeeder(
            context = this,
            mainHandler = mainHandler,
            callbacks = object : DemoReplayAndSeeder.Callbacks {
                override val metadataDb: MetadataDatabase
                    get() = this@AqlCollectorService.metadataDb
                override val ringStore: AqlRingBufferStore
                    get() = this@AqlCollectorService.ringStore
                override val stateMachine: ExcursionStateMachine
                    get() = this@AqlCollectorService.stateMachine

                override fun detachActiveExcursionIfMatching(excursionId: Long) {
                    this@AqlCollectorService.detachActiveExcursionIfMatching(excursionId)
                }

                override fun setActiveExcursionFromReplay(excursionId: Long, nowBucketSec: Long) {
                    lastPersistedExcursionEndId = excursionId
                    lastPersistedExcursionEndEpochSec = nowBucketSec
                    activeExcursionLatestSampleEpochSec = nowBucketSec
                    activeExcursionId = excursionId
                }

                override fun setFakeWifiSsidOverride(ssid: String?) {
                    this@AqlCollectorService.setFakeWifiSsidOverride(ssid)
                }

                override fun setManualKnownPlaceOverride(knownPlaceId: Int, refreshWifi: Boolean) {
                    wifiContextResolver.setManualKnownPlaceOverride(knownPlaceId)
                    if (refreshWifi) {
                        refreshWifiAndPlaceState()
                    }
                }

                override fun setRawWifiSsidIfBlank(ssid: String) {
                    wifiContextResolver.setRawWifiSsidIfBlank(ssid)
                }

                override fun reseedRollingTrackerFromRing(nowSec: Long) {
                    this@AqlCollectorService.reseedRollingTrackerFromRing(nowSec)
                }

                override fun refreshEffectiveSpeed() {
                    movementCollector.refreshEffectiveSpeed()
                }

                override fun updateOngoingForegroundNotification(force: Boolean) {
                    notificationManager.updateOngoingForegroundNotification(force)
                }

                override fun notifyListeners() {
                    this@AqlCollectorService.notifyListeners()
                }

                override fun handleDecodedFrame(
                    decoded: QingpingBleParser.DecodedQingpingFrame,
                    isSyntheticDemo: Boolean
                ) {
                    this@AqlCollectorService.handleDecodedFrame(
                        decoded = decoded,
                        isSyntheticDemo = isSyntheticDemo
                    )
                }

                override fun importExcursionFromXlsx(
                    input: InputStream,
                    timeShiftToNow: Boolean,
                    titleOverride: String?
                ): XlsxImporter.ImportResult? =
                    this@AqlCollectorService.importExcursionFromXlsx(
                        input = input,
                        timeShiftToNow = timeShiftToNow,
                        titleOverride = titleOverride
                    )
            }
        ).also { demoSeederInstance = it }
    }

    private val devCommandHandler: DevCommandHandler by lazy {
        DevCommandHandler(
            context = this,
            callbacks = object : DevCommandHandler.Callbacks {
                override val devConfig: DevKeepAliveConfig
                    get() = this@AqlCollectorService.devConfig
                override val lastSampledFrame: QingpingBleParser.DecodedQingpingFrame?
                    get() = this@AqlCollectorService.lastSampledFrame
                override val hwLogger: HardwareDiagnosticLogger
                    get() = this@AqlCollectorService.hwLogger

                override fun seedDemoHistoryCalendar(
                    anchorDate: LocalDate,
                    preserveExistingUserState: Boolean
                ): LocalDate = this@AqlCollectorService.seedDemoHistoryCalendar(
                    anchorDate = anchorDate,
                    preserveExistingUserState = preserveExistingUserState
                )

                override fun setFakeWifiSsidOverride(ssid: String?) {
                    this@AqlCollectorService.setFakeWifiSsidOverride(ssid)
                }

                override fun logDeveloperNote(note: String) {
                    this@AqlCollectorService.logDeveloperNote(note)
                }

                override fun updateDevKeepAliveConfig(
                    strategy: KeepAlivePayloadStrategy,
                    intervalSec: Int,
                    retryCooldownSec: Int,
                    triggerOnFe95Adv: Boolean,
                    deduplicateFdcdTrace: Boolean,
                    reason: String
                ) {
                    this@AqlCollectorService.updateDevKeepAliveConfig(
                        strategy = strategy,
                        intervalSec = intervalSec,
                        retryCooldownSec = retryCooldownSec,
                        triggerOnFe95Adv = triggerOnFe95Adv,
                        deduplicateFdcdTrace = deduplicateFdcdTrace,
                        reason = reason
                    )
                }

                override fun queueOtaUpgrade(url: String) {
                    gattSessionController.queueOtaUpgrade(url)
                }

                override fun queueWifiCredentials(ssid: String, password: String) {
                    gattSessionController.queueWifiCredentials(ssid, password)
                }

                override fun queueOneShotGattScript(script: String) {
                    gattSessionController.queueOneShotGattScript(script)
                }

                override fun triggerImmediateKeepAlivePoke(reason: String) {
                    this@AqlCollectorService.triggerImmediateKeepAlivePoke(reason)
                }

                override fun resetDevSessionState() {
                    this@AqlCollectorService.resetDevSessionState()
                }

                override fun stopDemoStream() {
                    this@AqlCollectorService.stopDemoStream()
                }

                override fun startLivePlaybackFromXlsx(
                    file: File,
                    startOffsetSec: Long,
                    intervalMs: Long,
                    titleOverride: String?,
                    importPriorNotes: Boolean,
                    clearExistingTrips: Boolean
                ): Boolean = this@AqlCollectorService.startLivePlaybackFromXlsx(
                    file = file,
                    startOffsetSec = startOffsetSec,
                    intervalMs = intervalMs,
                    titleOverride = titleOverride,
                    importPriorNotes = importPriorNotes,
                    clearExistingTrips = clearExistingTrips
                )

                override fun appendRawFrameLog(entry: String) {
                    this@AqlCollectorService.appendRawFrameLog(entry)
                }

                override fun setGattStatusText(status: String) {
                    gattSessionController.setGattStatusText(status)
                }

                override fun notifyListeners() {
                    this@AqlCollectorService.notifyListeners()
                }
            }
        )
    }

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            val nowMs = System.currentTimeMillis()
            val nowSec = nowMs / 1000L
            val batchGraceSec = if (bleScanController.activeScanReportDelayMs > BACKGROUND_BLE_BATCH_REPORT_DELAY_MS) {
                bleScanController.activeScanReportDelayMs / 1_000L
            } else {
                0L
            }
            val transition = stateMachine.onTimerTick(nowSec, bleFreshnessGraceSec = batchGraceSec)
            applyStateTransition(transition, nowSec)
            val cleanupAt = pendingBlipCleanupAfterEpochSec
            if (cleanupAt != null && nowSec >= cleanupAt) {
                pendingBlipCleanupAfterEpochSec = null
                metadataDb.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowSec)
            }
            movementCollector.refreshEffectiveSpeed()
            if (maybeSleepForAbsentCompanion(nowMs)) {
                return
            }
            bleScanController.flushPendingBatchIfStale(nowMs)
            bleScanController.syncBleScanModeIfNeeded()
            movementCollector.syncGpsRequestParamsIfNeeded()
            movementCollector.syncStepSensorBatchLatencyIfNeeded()
            bleScanController.restartScanIfStalled()
            notificationManager.updateOngoingForegroundNotification()
            notifyListeners()
            isWatchdogScheduled = true
            mainHandler.postDelayed(this, computeNextWatchdogDelayForCurrentState(nowMs))
        }
    }

    private fun computeNextWatchdogDelayForCurrentState(nowMs: Long = System.currentTimeMillis()): Long {
        val hasBoundUiClients = boundClientCount > 0 || listeners.isNotEmpty()
        val hasActiveGattOrOta = gattSessionController.hasActiveGattOrPendingOps()
        val isRecentCompanionWake =
            lastCompanionAppearedMs > 0L && (nowMs - lastCompanionAppearedMs) < COMPANION_WAKE_BOOST_WINDOW_MS
        val isPendingPostUnbindTransition = !hasBoundUiClients &&
            lastUiUnbindMs > 0L &&
            (nowMs - lastUiUnbindMs) < (BLE_BATCH_POST_UNBIND_GRACE_MS + WATCHDOG_FAST_INTERVAL_MS)
        return computeNextWatchdogDelayMs(
            collectorState = stateMachine.currentState,
            hasBoundUiClients = hasBoundUiClients,
            isPendingWifiLossDebounce = stateMachine.isPendingWifiLossDebounce,
            hasPendingBlipCleanup = pendingBlipCleanupAfterEpochSec != null,
            hasActiveGattOrOta = hasActiveGattOrOta,
            isRecentCompanionWake = isRecentCompanionWake,
            isPendingPostUnbindTransition = isPendingPostUnbindTransition
        )
    }

    private fun rescheduleWatchdogSoon() {
        if (isSleepingForAbsentCompanion || isUserStopping) return
        mainHandler.removeCallbacks(watchdogRunnable)
        isWatchdogScheduled = true
        mainHandler.postDelayed(watchdogRunnable, WATCHDOG_FAST_INTERVAL_MS)
    }

    private fun ensureWatchdogScheduled() {
        if (!isWatchdogScheduled) {
            isWatchdogScheduled = true
            mainHandler.postDelayed(watchdogRunnable, WATCHDOG_FAST_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val incompatible = findIncompatibleNewerStorage(applicationContext)
        if (incompatible != null) {
            lastIncompatibleStorageState = incompatible
            abortedForIncompatibleStorage = true
            Log.w(TAG, "Aborting service startup due to newer storage format: $incompatible")
            return
        }
        val db = MetadataDatabase(applicationContext)
        try {
            db.writableDatabase
        } catch (e: MetadataDatabase.UnsupportedNewerDatabaseVersionException) {
            runCatching { db.close() }
            val state = IncompatibleStorageState(
                dbSchemaVersion = e.onDiskVersion,
                ringFormatVersion = null
            )
            lastIncompatibleStorageState = state
            abortedForIncompatibleStorage = true
            Log.w(TAG, "Aborting service startup due to newer SQLite schema: $state")
            return
        }
        lastIncompatibleStorageState = null
        instance = this
        val identifierMode = currentBleIdentifierMode()
        val nowMs = System.currentTimeMillis()
        serviceStartedAtMs = nowMs
        idleOutOfRangeSinceMs = nowMs
        metadataDb = db
        val ringFile = File(filesDir, DEFAULT_RING_FILE_NAME)
        ringStore = AqlRingBufferStore(ringFile, deviceId = 1L)
        metadataDb.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore)
        DailySummaryEngine.finalizeCompletedRingDays(ringStore, metadataDb, deviceId = 1L)
        lastFinalizedLocalDate = LocalDate.now()
        stateMachine.wifiLossDebounceSec = getWifiLossDebounceSec()
        batteryScanProfile = getBatteryScanProfile()
        hotUiPrefsCache = HotUiPrefsCache(this).apply { register() }
        devConfig = loadDevKeepAliveConfig()
        hwLogger = HardwareDiagnosticLogger(File(filesDir, "hw_bringup_trace.jsonl")).apply {
            configHeaderProvider = { devConfig.toLogMap() }
        }
        hwLogger.logEvent(
            "SERVICE_START",
            mapOf("sdk_int" to android.os.Build.VERSION.SDK_INT) + devConfig.toLogMap()
        )

        powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        bleScanController = BleScanController(
            context = this,
            mainHandler = mainHandler,
            identifierMode = identifierMode,
            callbacks = object : BleScanController.Callbacks {
                override val hwLogger: HardwareDiagnosticLogger
                    get() = this@AqlCollectorService.hwLogger
                override val stateMachine: ExcursionStateMachine
                    get() = this@AqlCollectorService.stateMachine
                override val devConfig: DevKeepAliveConfig
                    get() = this@AqlCollectorService.devConfig

                override fun isSleepingForAbsentCompanion(): Boolean = isSleepingForAbsentCompanion

                override fun isExternalPowerConnected(): Boolean = isExternalPowerConnected

                override fun getBatteryScanProfile(): BatteryScanProfile = batteryScanProfile

                override fun hasBoundUiClients(): Boolean =
                    boundClientCount > 0 || listeners.isNotEmpty()

                override fun getLastUiUnbindMs(): Long = lastUiUnbindMs

                override fun getLastCompanionAppearedMs(): Long = lastCompanionAppearedMs

                override fun isDeveloperModeEnabled(): Boolean = hotUiPrefsCache.developerModeEnabled

                override fun isConfirmedPassiveBroadcast(): Boolean = isPassiveBroadcastConfirmed

                override fun isLocationActive(): Boolean = movementCollector.isLocationActive

                override fun hasActiveGattSession(): Boolean =
                    gattSessionController.hasActiveGattSession()

                override fun hasActiveGattOrPendingOps(): Boolean =
                    gattSessionController.hasActiveGattOrPendingOps()

                override fun needsActiveUnprovisionedGattDiscovery(): Boolean =
                    gattSessionController.needsActiveUnprovisionedGattDiscovery()

                override fun onRealBleHeard(nowMs: Long) {
                    lastRealBleHeardMs = nowMs
                }

                override fun onNonFdcdQingpingHeard(device: android.bluetooth.BluetoothDevice, nowMs: Long) {
                    gattSessionController.onNonFdcdQingpingHeard(device, nowMs)
                }

                override fun onFdcdUnprovisionedHeard(
                    device: android.bluetooth.BluetoothDevice?,
                    packetTimestampMs: Long,
                    nowMs: Long
                ) {
                    gattSessionController.onFdcdUnprovisionedHeard(device, packetTimestampMs, nowMs)
                }

                override fun onDecodedFrameFromScan(
                    decoded: QingpingBleParser.DecodedQingpingFrame,
                    overTheAirBleAddress: String?,
                    advertisedDeviceName: String?
                ) {
                    handleDecodedFrame(
                        decoded = decoded,
                        overTheAirBleAddress = overTheAirBleAddress,
                        advertisedDeviceName = advertisedDeviceName,
                        isSyntheticDemo = false
                    )
                }

                override fun appendRawFrameLog(entry: String) {
                    this@AqlCollectorService.appendRawFrameLog(entry)
                }

                override fun notifyListeners() {
                    this@AqlCollectorService.notifyListeners()
                }
            }
        )
        gattSessionController = GattSessionController(
            context = this,
            mainHandler = mainHandler,
            callbacks = object : GattSessionController.Callbacks {
                override val devConfig: DevKeepAliveConfig
                    get() = this@AqlCollectorService.devConfig
                override val hwLogger: HardwareDiagnosticLogger
                    get() = this@AqlCollectorService.hwLogger

                override fun getLastSampledFrame(): QingpingBleParser.DecodedQingpingFrame? = lastSampledFrame

                override fun resolveConnectableQingpingDevice(): android.bluetooth.BluetoothDevice? =
                    bleScanController.resolveConnectableQingpingDevice()

                override fun getLastSeenBleDevice(): android.bluetooth.BluetoothDevice? =
                    bleScanController.lastSeenBleDevice

                override fun isSleepingForAbsentCompanion(): Boolean = isSleepingForAbsentCompanion

                override fun stopBleScan() {
                    bleScanController.stopBleScan()
                }

                override fun startBleScan() {
                    bleScanController.startBleScan()
                }

                override fun appendRawFrameLog(entry: String) {
                    this@AqlCollectorService.appendRawFrameLog(entry)
                }

                override fun notifyListeners() {
                    this@AqlCollectorService.notifyListeners()
                }
            }
        )

        wifiContextResolver = WifiContextResolver(
            context = this,
            mainHandler = mainHandler,
            callbacks = object : WifiContextResolver.Callbacks {
                override val metadataDb: MetadataDatabase
                    get() = this@AqlCollectorService.metadataDb

                override fun hasLocationForegroundCapability(): Boolean = hasLocationForegroundCapability

                override fun hasBoundUiClients(): Boolean = boundClientCount > 0

                override fun isDemoOrScreenshotMode(): Boolean =
                    isDemoStreamRunning || hotUiPrefsCache.demoDataEnabled

                override fun onWifiNetworkChanged() {
                    refreshWifiAndPlaceState(reRegisterWifiCallback = false)
                }
            }
        )
        movementCollector = MovementCollector(
            context = this,
            mainHandler = mainHandler,
            gpsMovementFilter = gpsMovementFilter,
            stepMovementEstimator = stepMovementEstimator,
            callbacks = object : MovementCollector.Callbacks {
                override fun hasBoundUiClients(): Boolean =
                    boundClientCount > 0 || listeners.isNotEmpty()

                override fun hasLocationForegroundCapability(): Boolean = hasLocationForegroundCapability

                override fun requestLocationForegroundCapabilityForGpsStart(): Boolean {
                    if (boundClientCount > 0 || hasBackgroundLocationPermission(this@AqlCollectorService)) {
                        startForegroundWithCurrentType("gps_start")
                    }
                    return hasLocationForegroundCapability
                }

                override fun logGpsDeferredNoLocationFgs(hasFineLocation: Boolean, hasBgLocation: Boolean) {
                    hwLogger.logEvent(
                        "GPS_START_DEFERRED_NO_LOCATION_FGS",
                        mapOf(
                            "has_fine_location" to hasFineLocation,
                            "has_bg_location" to hasBgLocation,
                            "bound_clients" to boundClientCount
                        )
                    )
                }

                override fun isDemoReplayContextOverrideActive(): Boolean =
                    this@AqlCollectorService.isDemoReplayContextOverrideActive

                override fun demoReplaySpeedMps(): Float? =
                    this@AqlCollectorService.demoReplaySpeedMps

                override fun demoReplayGpsAccuracyM(): Float? =
                    this@AqlCollectorService.demoReplayGpsAccuracyM

                override fun demoReplaySpeedSource(): StepMovementEstimator.SpeedSource? =
                    this@AqlCollectorService.demoReplaySpeedSource

                override fun onGpsCollectionStateChanged() {
                    bleScanController.syncBleScanModeIfNeeded()
                    notificationManager.updateOngoingForegroundNotification()
                }

                override fun onMovementSpeedUpdated() {
                    notifyListeners()
                }
            }
        )
        notificationManager = ServiceNotificationManager(
            context = this,
            callbacks = object : ServiceNotificationManager.Callbacks {
                override val stateMachine: ExcursionStateMachine
                    get() = this@AqlCollectorService.stateMachine
                override val metadataDb: MetadataDatabase
                    get() = this@AqlCollectorService.metadataDb
                override val rollingAverageTracker: RollingAverageTracker
                    get() = this@AqlCollectorService.rollingAverageTracker
                override val hwLogger: HardwareDiagnosticLogger
                    get() = this@AqlCollectorService.hwLogger

                override fun isSleepingOrStopping(): Boolean =
                    isSleepingForAbsentCompanion || isUserStopping

                override fun isScreenInteractive(): Boolean =
                    this@AqlCollectorService.isScreenInteractive()

                override fun hasActiveExcursion(): Boolean = activeExcursionId != null

                override fun getLatestFrame(): QingpingBleParser.DecodedQingpingFrame? = lastSampledFrame

                override fun getLatestCo2Ppm(): Int = latestCo2Ppm

                override fun getLatestPm25Ugm3(): Int = latestPm25Ugm3

                override fun getLatestTempC(): Float = latestTempC

                override fun getLatestHumidityPct(): Float = latestHumidityPct

                override fun isEffectiveGpsActive(): Boolean =
                    (movementCollector.isLocationActive && hasLocationForegroundCapability) ||
                        (isDemoReplayContextOverrideActive && demoReplayIsLocationActive)

                override fun isEffectiveStepSensorActive(): Boolean =
                    movementCollector.isStepSensorActive ||
                        (isDemoReplayContextOverrideActive && demoReplayIsStepSensorActive)

                override fun isDemoOrScreenshotMode(): Boolean =
                    isDemoStreamRunning ||
                        hotUiPrefsCache.demoDataEnabled ||
                        hotUiPrefsCache.screenshotAutomationActive
            }
        )

        hasLinkedCompanionDevice = CompanionDeviceHelper.hasAssociations(this)
        val observingCount = if (hasLinkedCompanionDevice) {
            CompanionDeviceHelper.ensureObservingAll(this) { stage, err ->
                hwLogger.logEvent(
                    "COMPANION_OBSERVE_ERROR",
                    mapOf("stage" to stage, "error" to "${err.javaClass.simpleName}: ${err.message}")
                )
            }
        } else {
            0
        }
        hwLogger.logEvent(
            "COMPANION_INIT",
            mapOf(
                "has_linked_companion" to hasLinkedCompanionDevice,
                "observing_count" to observingCount
            )
        )

        notificationManager.createNotificationChannels()
        registerPowerConnectionReceiver()
        registerScreenOnReceiver()
        restoreLastSampleFromRingBuffer()
        // Do not auto-seed synthetic demo data on startup so physical hardware ring buffers remain pure.
        isWatchdogScheduled = true
        mainHandler.post(watchdogRunnable)
    }

    private fun restoreLastSampleFromRingBuffer() {
        val nowSec = System.currentTimeMillis() / 1000L
        val last24hSlots = ringStore.queryRange(0, nowSec - 24L * 3600L, nowSec)
        rollingAverageTracker.seedFromRingSlots(last24hSlots, nowSec)
        val recentSlot = last24hSlots.lastOrNull { it.sampleCount > 0 && it.co2PpmMean > 0 } ?: return
        val dev = metadataDb.getPrimaryDevice()
        latestCo2Ppm = recentSlot.co2PpmMean
        latestPm25Ugm3 = recentSlot.pm25Mean.toInt()
        latestPm10Ugm3 = recentSlot.pm10Mean.toInt()
        latestTempC = recentSlot.tempCMean
        latestHumidityPct = recentSlot.humidityPctMean
        latestBatteryPct = recentSlot.batteryPctLast
        lastSampledFrame = QingpingBleParser.DecodedQingpingFrame(
            timestampMs = recentSlot.bucketEpochSec * 1000L,
            frameControl = 0x0A,
            isEventOrBindingFrame = false,
            productId = 0x24,
            productName = dev?.modelCode ?: "CGDN1",
            macAddress = dev?.macAddress ?: "00:00:00:00:00:00",
            temperatureC = recentSlot.tempCMean,
            humidityPct = recentSlot.humidityPctMean,
            batteryPct = recentSlot.batteryPctLast.takeIf { it in 0..100 },
            pm25Ugm3 = recentSlot.pm25Mean.toInt(),
            pm10Ugm3 = recentSlot.pm10Mean.toInt(),
            co2Ppm = recentSlot.co2PpmMean,
            rssiDbm = recentSlot.rssiDbmLast,
            rawHex = "",
            unknownTlvs = emptyList()
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (abortedForIncompatibleStorage) {
            runCatching {
                startForeground(
                    NOTIFICATION_ID_FOREGROUND,
                    ServiceNotificationManager.buildIncompatibleStorageStoppingNotification(this),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val startReason = intent?.getStringExtra(EXTRA_START_REASON)
            ?: if (intent == null) "sticky_restart" else "activity"
        val nowMs = System.currentTimeMillis()
        isUserStopping = false
        if (startReason == "activity" || intent?.action == ACTION_DEV_COMMAND) {
            setUserStoppedService(this, false)
        }
        val wasSleeping = isSleepingForAbsentCompanion
        isSleepingForAbsentCompanion = false
        if (wasSleeping) {
            serviceStartedAtMs = nowMs
            if (stateMachine.currentState == ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE) {
                idleOutOfRangeSinceMs = nowMs
            }
        }
        if (startReason == "companion_device_appeared" || startReason == "companion_presence_event") {
            if (shouldApplyCompanionWakeBoost(
                    wasSleepingForAbsentCompanion = isSleepingForAbsentCompanion,
                    isBleScanning = bleScanController.isScanning,
                    collectorState = stateMachine.currentState
                )
            ) {
                lastCompanionAppearedMs = nowMs
            }
            companionDisappearedAtMs = null
        }
        hwLogger.logEvent(
            "SERVICE_START_COMMAND",
            mapOf("reason" to startReason, "start_id" to startId)
        )
        val hadLocationCap = hasLocationForegroundCapability
        val enteredForeground = startForegroundWithCurrentType(startReason)
        if (!enteredForeground) {
            postResumeRequiredNotification(this, startReason)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        cancelResumeRequiredNotification(this)
        if (!wifiContextResolver.hasRegisteredCallback()) {
            wifiContextResolver.registerCallback()
            refreshWifiAndPlaceState(reRegisterWifiCallback = false)
        } else if (!hadLocationCap && hasLocationForegroundCapability) {
            refreshWifiAndPlaceState(reRegisterWifiCallback = true)
        }
        ensureWatchdogScheduled()
        if (intent?.action == ACTION_DEV_COMMAND && isDevCommandAuthorized(this)) {
            devCommandHandler.handleDevCommandIntent(intent)
        }
        if (!gattSessionController.hasActiveGattSession()) {
            startBleScan()
        }
        val demoDataEnabled = hotUiPrefsCache.demoDataEnabled
        val persistedDemoStream = ServicePreferences.isDemoStreamEnabled(this)
        if (!demoDataEnabled && persistedDemoStream) {
            ServicePreferences.setDemoStreamEnabled(this, false)
        } else if (CollectorPolicies.shouldResumePersistedDemoStream(
                isDemoDataEnabled = demoDataEnabled,
                isDemoStreamPersisted = persistedDemoStream,
                isDemoStreamRunning = isDemoStreamRunning,
                isUserStopping = isUserStopping
            )
        ) {
            getOrCreateDemoSeeder().startDemoStream(persist = false)
        }
        return START_STICKY
    }

    private fun loadDevKeepAliveConfig(): DevKeepAliveConfig =
        ServicePreferences.loadDevKeepAliveConfig(this)

    fun updateDevKeepAliveConfig(
        strategy: KeepAlivePayloadStrategy = devConfig.strategy,
        intervalSec: Int = devConfig.intervalSec,
        retryCooldownSec: Int = devConfig.retryCooldownSec,
        triggerOnFe95Adv: Boolean = devConfig.triggerOnFe95Adv,
        deduplicateFdcdTrace: Boolean = devConfig.deduplicateFdcdTrace,
        reason: String = "ui_update"
    ) {
        val nextEpoch = devConfig.configEpoch + 1
        val updated = DevKeepAliveConfig(
            configEpoch = nextEpoch,
            strategy = strategy,
            intervalSec = intervalSec.coerceIn(30, 600),
            retryCooldownSec = retryCooldownSec.coerceIn(5, 120),
            triggerOnFe95Adv = triggerOnFe95Adv,
            deduplicateFdcdTrace = deduplicateFdcdTrace
        )
        devConfig = updated
        ServicePreferences.saveDevKeepAliveConfig(this, updated)
        hwLogger.logEvent(
            "DEV_CONFIG_CHANGED",
            updated.toLogMap() + mapOf("reason" to reason)
        )
        appendRawFrameLog("DEV CFG [epoch=${updated.configEpoch}]: strategy=${updated.strategy.id} int=${updated.intervalSec}s dedup=${updated.deduplicateFdcdTrace}")
        bleScanController.syncBleScanModeIfNeeded(force = true)
        notifyListeners()
    }

    fun logDeveloperNote(note: String) {
        if (note.isBlank()) return
        hwLogger.logEvent(
            "DEV_USER_NOTE",
            mapOf(
                "cfg_epoch" to devConfig.configEpoch,
                "strategy" to devConfig.strategy.id,
                "note" to note.trim()
            )
        )
        appendRawFrameLog("NOTE [epoch=${devConfig.configEpoch}]: ${note.trim()}")
        notifyListeners()
    }

    fun triggerImmediateKeepAlivePoke(reason: String = "manual_poke") {
        gattSessionController.triggerImmediateKeepAlivePoke(reason)
    }

    fun resetDevSessionState() {
        stopDemoStream()
        gattSessionController.resetSessionState()
        frameAssembler.clear()
        lastSampledFrame = null
        lastInterPacketDeltaMs = null
        latestCo2Ppm = 0
        latestPm25Ugm3 = 0
        latestPm10Ugm3 = 0
        latestTempC = 0f
        latestHumidityPct = 0f
        latestBatteryPct = 255
        isPassiveBroadcastConfirmed = false
        prevDecodedFrameCtrl = -1
        lastLoggedFdcdRawHex = ""
        lastLoggedFdcdTsMs = 0L
        skippedFdcdRepeatCount = 0
        lastRealBleHeardMs = 0L
        lastLiveTelemetryBleAddress = null
        lastLiveTelemetryDeviceName = null
        lastLiveTelemetryBleMs = 0L
        rawFrameHistory.clear()
        hasLinkedCompanionDevice = CompanionDeviceHelper.hasAssociations(this)
        bleScanController.resetSessionState()
        hwLogger.logEvent(
            "DEV_STATE_RESET",
            mapOf(
                "cfg_epoch" to devConfig.configEpoch,
                "developer_mode" to ServicePreferences.isDeveloperModeEnabled(this),
                "ble_scanning" to bleScanController.isScanning,
                "strategy" to devConfig.strategy.id,
                "dedup_fdcd" to devConfig.deduplicateFdcdTrace,
                "retry_sec" to devConfig.retryCooldownSec,
                "identifier_mode" to currentBleIdentifierMode().name,
                "version_name" to BuildConfig.VERSION_NAME,
                "has_companion_link" to hasLinkedCompanionDevice,
                "has_persisted_auth_token" to ServicePreferences.hasPersistedAuthToken(this),
                "demo_stream_running" to isDemoStreamRunning
            )
        )
        notificationManager.updateOngoingForegroundNotification()
        notifyListeners()
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (abortedForIncompatibleStorage) return null
        onClientBound()
        return binder
    }

    override fun onRebind(intent: Intent?) {
        if (abortedForIncompatibleStorage) return
        onClientBound()
    }

    private fun onClientBound() {
        boundClientCount++
        isUserStopping = false
        val wasSleeping = isSleepingForAbsentCompanion
        isSleepingForAbsentCompanion = false
        if (wasSleeping) {
            serviceStartedAtMs = System.currentTimeMillis()
            if (stateMachine.currentState == ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE) {
                idleOutOfRangeSinceMs = serviceStartedAtMs
            }
        }
        if (!wifiContextResolver.hasRegisteredCallback()) {
            wifiContextResolver.registerCallback()
        }
        if (!hasLocationForegroundCapability &&
            hasFineLocationPermission(this) &&
            !isSleepingForAbsentCompanion &&
            !isUserStopping
        ) {
            startForegroundWithCurrentType("client_bind")
        }
        flushActiveExcursionEndIfPending()
        refreshWifiAndPlaceState(reRegisterWifiCallback = true)
        movementCollector.syncGpsRequestParamsIfNeeded()
        movementCollector.syncStepSensorBatchLatencyIfNeeded()
        rescheduleWatchdogSoon()
        if (hasBluetoothScanPermission(this)) {
            startBleScan()
            bleScanController.syncBleScanModeIfNeeded(force = true)
        }
    }

    fun hasEncounteredBackgroundWifiRestriction(): Boolean =
        wifiContextResolver.encounteredBackgroundWifiRestriction

    fun consumeEncounteredBackgroundWifiRestriction(): Boolean =
        wifiContextResolver.consumeEncounteredBackgroundWifiRestriction()

    internal fun markBackgroundWifiRestrictionForTesting() {
        wifiContextResolver.markBackgroundWifiRestrictionForTesting()
    }

    fun onLocationPermissionStateChanged() {
        if (hasBackgroundLocationPermission(this)) {
            wifiContextResolver.clearBackgroundWifiRestriction()
            cancelRestrictedWifiTripInterruptedNotification(this)
        }
        if (!hasLocationForegroundCapability &&
            hasFineLocationPermission(this) &&
            !isSleepingForAbsentCompanion &&
            !isUserStopping
        ) {
            startForegroundWithCurrentType("permission_change")
        }
        refreshWifiAndPlaceState(reRegisterWifiCallback = true)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (abortedForIncompatibleStorage) return false
        boundClientCount = (boundClientCount - 1).coerceAtLeast(0)
        if (boundClientCount == 0) {
            lastUiUnbindMs = System.currentTimeMillis()
            rescheduleWatchdogSoon()
        }
        return true
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        isWatchdogScheduled = false
        if (abortedForIncompatibleStorage) {
            if (instance === this) instance = null
            super.onDestroy()
            return
        }
        if (::notificationManager.isInitialized) {
            notificationManager.clearAllState()
            notificationManager.cancelManualTripStopSuggestionNotification()
        }
        unregisterPowerConnectionReceiver()
        unregisterScreenOnReceiver()
        if (::bleScanController.isInitialized) {
            bleScanController.stopBleScan()
        }
        if (::gattSessionController.isInitialized) {
            gattSessionController.disconnectGatt()
        }
        if (::movementCollector.isInitialized) {
            movementCollector.stopAll()
        }
        if (::wifiContextResolver.isInitialized) {
            wifiContextResolver.unregisterCallback()
            wifiContextResolver.clearBackgroundWifiRestriction()
        }
        hasLocationForegroundCapability = false
        if (::hotUiPrefsCache.isInitialized) {
            hotUiPrefsCache.unregister()
        }
        flushActiveExcursionEndIfPending()
        ringStore.flush()
        ringStore.close()
        metadataDb.close()
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun registerPowerConnectionReceiver() {
        val batteryStatus = runCatching {
            registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val pluggedFlags = batteryStatus?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        isExternalPowerConnected = pluggedFlags != 0

        if (!isPowerReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            }
            runCatching {
                ContextCompat.registerReceiver(
                    this,
                    powerConnectionReceiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                isPowerReceiverRegistered = true
            }
        }
    }

    private fun unregisterPowerConnectionReceiver() {
        if (!isPowerReceiverRegistered) return
        runCatching {
            unregisterReceiver(powerConnectionReceiver)
        }
        isPowerReceiverRegistered = false
    }

    private fun registerScreenOnReceiver() {
        if (isScreenOnReceiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON)
        runCatching {
            ContextCompat.registerReceiver(
                this,
                screenOnReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isScreenOnReceiverRegistered = true
        }
    }

    private fun unregisterScreenOnReceiver() {
        if (!isScreenOnReceiverRegistered) return
        runCatching {
            unregisterReceiver(screenOnReceiver)
        }
        isScreenOnReceiverRegistered = false
    }

    private fun isScreenInteractive(): Boolean = powerManager?.isInteractive ?: true

    fun refreshCompanionAssociationCache() {
        val linked = CompanionDeviceHelper.hasAssociations(this)
        hasLinkedCompanionDevice = linked
        if (linked) {
            cancelCompanionLinkSuggestionNotification(this)
            CompanionDeviceHelper.ensureObservingAll(this)
        }
    }

    private fun onCompanionPresenceChanged(appeared: Boolean, reason: String) {
        val nowMs = System.currentTimeMillis()
        val applyWakeBoost = if (appeared) {
            shouldApplyCompanionWakeBoost(
                wasSleepingForAbsentCompanion = isSleepingForAbsentCompanion,
                isBleScanning = bleScanController.isScanning,
                collectorState = stateMachine.currentState
            )
        } else {
            false
        }
        val eventMap = LinkedHashMap<String, Any?>(3)
        eventMap["reason"] = reason
        eventMap["state"] = stateMachine.currentState.name
        if (appeared) {
            eventMap["wake_boost_applied"] = applyWakeBoost
        }
        hwLogger.logEvent(
            if (appeared) "COMPANION_DEVICE_APPEARED" else "COMPANION_DEVICE_DISAPPEARED",
            eventMap
        )
        if (appeared) {
            if (applyWakeBoost) {
                lastCompanionAppearedMs = nowMs
            }
            companionDisappearedAtMs = null
            isSleepingForAbsentCompanion = false
            cancelResumeRequiredNotification(this)
            ensureWatchdogScheduled()
            if (hasBluetoothScanPermission(this)) {
                if (!bleScanController.isScanning) {
                    startBleScan()
                }
                if (applyWakeBoost) {
                    bleScanController.syncBleScanModeIfNeeded()
                }
            }
        } else {
            companionDisappearedAtMs = nowMs
        }
    }

    private fun maybeSleepForAbsentCompanion(nowMs: Long): Boolean {
        if (isSleepingForAbsentCompanion || !hasLinkedCompanionDevice) return false
        val input = CompanionIdleSleepInput(
            hasLinkedCompanionDevice = hasLinkedCompanionDevice,
            collectorState = stateMachine.currentState,
            hasActiveExcursion = activeExcursionId != null,
            hasPendingBlipCleanup = pendingBlipCleanupAfterEpochSec != null,
            hasBoundUiClients = boundClientCount > 0 || listeners.isNotEmpty(),
            isDemoStreamRunning = isDemoStreamRunning,
            isOtaUpgradeInFlight = gattSessionController.isOtaUpgradeInFlight,
            hasActiveGattSession = gattSessionController.hasActiveGattSession(),
            isInUnprovisionedGattKeepAliveWindow = gattSessionController.isInUnprovisionedGattKeepAliveWindow(nowMs),
            isManualExcursionOverride = stateMachine.isManualExcursionOverride,
            nowMs = nowMs,
            idleOutOfRangeSinceMs = idleOutOfRangeSinceMs,
            lastUiUnbindMs = lastUiUnbindMs,
            serviceStartedAtMs = serviceStartedAtMs,
            lastCompanionAppearedMs = lastCompanionAppearedMs,
            companionDisappearedAtMs = companionDisappearedAtMs,
            lastLiveBleHeardMs = lastRealBleHeardMs
        )
        if (!shouldSleepForAbsentCompanion(input)) return false

        val observingCount = CompanionDeviceHelper.ensureObservingAll(this) { stage, err ->
            hwLogger.logEvent(
                "COMPANION_OBSERVE_ERROR",
                mapOf("stage" to stage, "error" to "${err.javaClass.simpleName}: ${err.message}")
            )
        }
        if (observingCount <= 0) {
            hasLinkedCompanionDevice = CompanionDeviceHelper.hasAssociations(this)
            hwLogger.logEvent(
                "COMPANION_IDLE_SLEEP_ABORTED",
                mapOf(
                    "reason" to "no_active_presence_observation",
                    "has_linked_companion" to hasLinkedCompanionDevice
                )
            )
            return false
        }

        isSleepingForAbsentCompanion = true
        isWatchdogScheduled = false
        hwLogger.logEvent(
            "COMPANION_IDLE_SLEEP",
            mapOf(
                "observing_count" to observingCount,
                "idle_ms" to (nowMs - (idleOutOfRangeSinceMs ?: nowMs)),
                "since_unbind_ms" to if (lastUiUnbindMs > 0L) (nowMs - lastUiUnbindMs) else -1L,
                "since_appeared_ms" to if (lastCompanionAppearedMs > 0L) (nowMs - lastCompanionAppearedMs) else -1L,
                "disappeared_at_ms" to (companionDisappearedAtMs ?: -1L),
                "last_real_ble_ms" to lastRealBleHeardMs
            )
        )
        stopBleScan()
        stopForeground(STOP_FOREGROUND_REMOVE)
        hasLocationForegroundCapability = false
        notificationManager.clearStatusNotificationKey()
        ringStore.flush()
        stopSelf()
        return true
    }

    fun getRecentActiveLinkableMonitor(
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = ACTIVE_MONITOR_LINK_MAX_AGE_MS
    ): ActiveLinkableMonitor? {
        if (isDemoStreamRunning || hotUiPrefsCache.demoDataEnabled) return null
        val addr = CompanionDeviceHelper.normalizeBluetoothMac(lastLiveTelemetryBleAddress) ?: return null
        if (lastLiveTelemetryBleMs <= 0L || (nowMs - lastLiveTelemetryBleMs) > maxAgeMs) return null
        return ActiveLinkableMonitor(
            bleAddress = addr,
            displayName = lastLiveTelemetryDeviceName
        )
    }

    fun addListener(listener: (LiveTelemetrySnapshot) -> Unit) {
        listeners.add(listener)
        listener(buildSnapshot())
    }

    fun removeListener(listener: (LiveTelemetrySnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun addUserStopListener(listener: () -> Unit) {
        userStopListeners.add(listener)
    }

    fun removeUserStopListener(listener: () -> Unit) {
        userStopListeners.remove(listener)
    }

    fun requestUserStop(reason: String, allowDuringActiveExcursion: Boolean): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { requestUserStop(reason, allowDuringActiveExcursion) }
            return true
        }
        if (isUserStopping) return true
        val excId = activeExcursionId
        if (!allowDuringActiveExcursion && excId != null) {
            hwLogger.logEvent(
                "USER_STOP_IGNORED_ACTIVE_EXCURSION",
                mapOf("reason" to reason, "excursion_id" to excId)
            )
            return false
        }

        isUserStopping = true
        isWatchdogScheduled = false
        setUserStoppedService(this, true)
        hwLogger.logEvent(
            "USER_STOP_SERVICE",
            mapOf("reason" to reason, "had_active_excursion" to (excId != null))
        )

        if (excId != null) {
            val nowSec = System.currentTimeMillis() / 1000L
            metadataDb.updateOngoingExcursionEnd(
                excId,
                nowSec,
                closeExcursion = true,
                ringStore = ringStore
            )
            activeExcursionId = null
            resetActiveExcursionEndTracking()
        }

        stopDemoStream()
        mainHandler.removeCallbacks(watchdogRunnable)
        bleScanController.stopBleScan()
        gattSessionController.disconnectGatt()
        movementCollector.stopAll()
        notificationManager.cancelManualTripStopSuggestionNotification()
        cancelResumeRequiredNotification(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        hasLocationForegroundCapability = false
        notificationManager.clearStatusNotificationKey()
        userStopListeners.toList().forEach { it() }
        ringStore.flush()
        stopSelf()
        return true
    }

    fun setExcursionBleMode(mode: BleCollectionMode) {
        stateMachine.userExcursionBleMode = mode
        val nowSec = System.currentTimeMillis() / 1000L
        val transition = stateMachine.onTimerTick(nowSec)
        applyStateTransition(transition, nowSec)
        notifyListeners()
    }

    fun setStrictFdcdScanFilter(strict: Boolean) {
        bleScanController.setStrictFdcdScanFilter(strict)
    }

    fun setManualKnownPlaceOverride(knownPlaceId: Int) {
        wifiContextResolver.setManualKnownPlaceOverride(knownPlaceId)
        refreshWifiAndPlaceState()
    }

    fun isManualKnownPlaceOverrideActive(): Boolean =
        wifiContextResolver.isManualKnownPlaceOverrideActive()

    fun detachActiveExcursionIfMatching(excursionId: Long) {
        if (activeExcursionId == excursionId) {
            activeExcursionId = null
            resetActiveExcursionEndTracking()
        }
    }

    private fun resetActiveExcursionEndTracking() {
        activeExcursionLatestSampleEpochSec = 0L
        lastPersistedExcursionEndId = null
        lastPersistedExcursionEndEpochSec = 0L
    }

    private fun recordActiveExcursionSampleAndPersistIfDue(
        excId: Long,
        sampleEpochSec: Long,
        force: Boolean = false
    ) {
        activeExcursionLatestSampleEpochSec = maxOf(activeExcursionLatestSampleEpochSec, sampleEpochSec)
        val hasBoundUiClients = boundClientCount > 0 || listeners.isNotEmpty()
        if (shouldPersistOngoingExcursionEnd(
                excursionId = excId,
                latestSampleEpochSec = activeExcursionLatestSampleEpochSec,
                lastPersistedExcursionId = lastPersistedExcursionEndId,
                lastPersistedEpochSec = lastPersistedExcursionEndEpochSec,
                hasBoundUiClients = hasBoundUiClients,
                force = force
            )
        ) {
            metadataDb.updateOngoingExcursionEnd(
                excId,
                activeExcursionLatestSampleEpochSec,
                closeExcursion = false
            )
            lastPersistedExcursionEndId = excId
            lastPersistedExcursionEndEpochSec = activeExcursionLatestSampleEpochSec
        }
    }

    private fun flushActiveExcursionEndIfPending() {
        val excId = activeExcursionId ?: return
        val latest = activeExcursionLatestSampleEpochSec
        if (latest > 0L && (lastPersistedExcursionEndId != excId || latest > lastPersistedExcursionEndEpochSec)) {
            recordActiveExcursionSampleAndPersistIfDue(excId, latest, force = true)
        }
    }

    fun getWifiLossDebounceSec(): Long =
        ServicePreferences.getWifiLossDebounceSec(this)

    fun setWifiLossDebounceSec(debounceSec: Long) {
        val clamped = ServicePreferences.setWifiLossDebounceSec(this, debounceSec)
        stateMachine.wifiLossDebounceSec = clamped
        val nowSec = System.currentTimeMillis() / 1000L
        val transition = stateMachine.onTimerTick(nowSec)
        applyStateTransition(transition, nowSec)
        notificationManager.updateOngoingForegroundNotification()
        notifyListeners()
    }

    fun getBatteryScanProfile(): BatteryScanProfile =
        ServicePreferences.getBatteryScanProfile(this)

    fun setBatteryScanProfile(profile: BatteryScanProfile) {
        ServicePreferences.setBatteryScanProfile(this, profile)
        batteryScanProfile = profile
        bleScanController.syncBleScanModeIfNeeded(force = true)
        notifyListeners()
    }

    fun startManualExcursion(): Long? {
        val nowSec = System.currentTimeMillis() / 1000L
        val transition = stateMachine.onManualTripStart(nowSec)
        applyStateTransition(transition, nowSec)
        activeExcursionId?.let { excId -> metadataDb.markExcursionManual(excId) }
        notificationManager.updateOngoingForegroundNotification()
        notifyListeners()
        return activeExcursionId
    }

    fun endManualExcursion() {
        val nowSec = System.currentTimeMillis() / 1000L
        val transition = stateMachine.onManualTripEnd(nowSec)
        applyStateTransition(transition, nowSec)
        notificationManager.updateOngoingForegroundNotification()
        notifyListeners()
    }

    fun setFakeWifiSsidOverride(ssid: String?) {
        wifiContextResolver.setFakeWifiSsidOverride(ssid)
        refreshWifiAndPlaceState()
    }

    fun refreshWifiAndPlaceState(reRegisterWifiCallback: Boolean = false) {
        wifiContextResolver.ensureRegisteredAndReRegisterIfNeeded(reRegisterWifiCallback)
        val knownPlaces = metadataDb.getKnownPlaces()
        val hasPlaces = knownPlaces.isNotEmpty()
        val (matchedPlace, effectiveWifiAccess) = wifiContextResolver.resolveForContextOrPacket(knownPlaces)
        val nowSec = System.currentTimeMillis() / 1000L
        val transition = stateMachine.onWifiContextChanged(
            timestampEpochSec = nowSec,
            connectedKnownPlaceId = matchedPlace?.id ?: 0,
            hasConfiguredKnownPlaces = hasPlaces,
            wifiIdentityAccessState = effectiveWifiAccess
        )
        applyStateTransition(transition, nowSec)
        notificationManager.updateOngoingForegroundNotification()
        notifyListeners()
    }

    /**
     * Called ONLY when the user explicitly creates or links a Saved Wi-Fi Place in Settings,
     * backfilling recent stationary indoor slots (up to 30m, never overlapping any excursion).
     */
    fun backfillNewlySavedKnownPlace(placeId: Int) {
        if (placeId <= 0) return
        val nowSec = System.currentTimeMillis() / 1000L
        val latestExcursionEnd = metadataDb.getExcursions()
            .maxOfOrNull { it.endEpochSec ?: nowSec } ?: 0L
        val safeStartSec = maxOf(nowSec - 30L * 60L, latestExcursionEnd + 15L)
        if (nowSec >= safeStartSec) {
            ringStore.markStationaryRangeAsKnownPlace(safeStartSec, nowSec, placeId)
        }
        refreshWifiAndPlaceState()
    }

    fun bookmarkActiveExcursion() {
        flushActiveExcursionEndIfPending()
        ringStore.flush()
        val excId = activeExcursionId ?: metadataDb.getExcursions().firstOrNull()?.id ?: return
        val saved = metadataDb.setExcursionPinned(excId, true, ringStore)
        if (!saved) {
            Toast.makeText(
                applicationContext,
                getString(R.string.toast_pin_storage_error),
                Toast.LENGTH_SHORT
            ).show()
        }
        notificationManager.updateOngoingForegroundNotification()
        notifyListeners()
    }

    fun onUserDismissedAlert(metric: AlertEvaluator.MetricType) {
        alertEvaluator.onUserDismissedNotification(metric)
    }

    fun triggerManualGattInspection() {
        gattSessionController.triggerManualGattInspection()
    }

    fun disconnectGatt(clearOtaFlag: Boolean = true) {
        gattSessionController.disconnectGatt(clearOtaFlag)
    }

    fun startBleScan() {
        bleScanController.startBleScan()
    }

    fun stopBleScan(force: Boolean = false) {
        bleScanController.stopBleScan(force)
    }

    private fun handleDecodedFrame(
        decoded: QingpingBleParser.DecodedQingpingFrame,
        overTheAirBleAddress: String? = null,
        advertisedDeviceName: String? = null,
        isSyntheticDemo: Boolean = false
    ) {
        val frameCtrlHex = String.format(Locale.US, "0x%02X", decoded.frameControl)
        if (decoded.isShutdownZeroFrame) {
            isPassiveBroadcastConfirmed = false
            prevDecodedFrameCtrl = decoded.frameControl
            gattSessionController.onShutdownZeroFrame()
            if (!isSyntheticDemo) {
                lastRealBleHeardMs = 0L
            }
            appendRawFrameLog(
                "[${decoded.macAddress}] (SHUTDOWN-ZERO, frameCtrl=$frameCtrlHex) | ${decoded.rawHex}"
            )
            hwLogger.logEvent(
                "BLE_ADV_FDCD_SHUTDOWN_ZERO",
                mapOf(
                    "cfg_epoch" to devConfig.configEpoch,
                    "mac" to decoded.macAddress,
                    "frame_ctrl_hex" to frameCtrlHex,
                    "rssi_dbm" to decoded.rssiDbm,
                    "raw_hex" to decoded.rawHex
                )
            )
            bleScanController.syncBleScanModeIfNeeded()
            notifyListeners()
            return
        }

        isPassiveBroadcastConfirmed = decoded.isProvisionedNormalMode || decoded.isBtHomeV2

        val assembled = frameAssembler.onFrame(decoded)
        val wasProvisioned = lastSampledFrame?.isProvisionedNormalMode == true
        lastSampledFrame = decoded
        if (wasProvisioned && !decoded.isProvisionedNormalMode && !decoded.isBtHomeV2) {
            gattSessionController.onUnprovisionedModeEntered()
        }
        lastInterPacketDeltaMs = assembled.interPacketDeltaMs
        val deltaMs = assembled.interPacketDeltaMs ?: -1L
        gattSessionController.onMonitorFrameAssembled(decoded.timestampMs, deltaMs)

        val gapThresholdMs = maxOf(10_000L, bleScanController.activeScanReportDelayMs + 5_000L)
        if (deltaMs >= gapThresholdMs) {
            hwLogger.logEvent(
                "BLE_TELEMETRY_GAP",
                mapOf(
                    "cfg_epoch" to devConfig.configEpoch,
                    "mac" to decoded.macAddress,
                    "gap_ms" to deltaMs,
                    "prev_ctrl" to if (prevDecodedFrameCtrl >= 0) String.format(Locale.US, "0x%02X", prevDecodedFrameCtrl) else "none",
                    "new_ctrl" to frameCtrlHex
                )
            )
        }
        prevDecodedFrameCtrl = decoded.frameControl

        if (decoded.isWarmupZeroCo2) {
            hwLogger.logEvent(
                "BLE_WARMUP_ZERO_CO2",
                mapOf(
                    "cfg_epoch" to devConfig.configEpoch,
                    "mac" to decoded.macAddress,
                    "frame_ctrl_hex" to frameCtrlHex,
                    "temp_c" to (decoded.temperatureC ?: 0f),
                    "humidity_pct" to (decoded.humidityPct ?: 0f),
                    "raw_hex" to decoded.rawHex
                )
            )
        }

        latestCo2Ppm = assembled.mergedCo2Ppm
        latestPm25Ugm3 = assembled.mergedPm25Ugm3
        latestPm10Ugm3 = assembled.mergedPm10Ugm3
        latestTempC = assembled.mergedTemperatureC
        latestHumidityPct = assembled.mergedHumidityPct
        latestBatteryPct = assembled.mergedBatteryPct

        val isDevMode = hotUiPrefsCache.developerModeEnabled
        if (isDevMode || boundClientCount > 0 || listeners.isNotEmpty()) {
            val deltaStr = assembled.interPacketDeltaMs?.let { String.format(Locale.US, "+%.1fs", it / 1000.0) } ?: "first"
            appendRawFrameLog(
                "[${decoded.macAddress}] ($deltaStr, ${decoded.rssiDbm}dBm) CO2=${latestCo2Ppm} PM2.5=${latestPm25Ugm3} T=${latestTempC}C RH=${latestHumidityPct}% | ${decoded.rawHex}"
            )
        }

        if (isDevMode) {
            val shouldSkipDuplicateLog = devConfig.deduplicateFdcdTrace &&
                decoded.rawHex == lastLoggedFdcdRawHex &&
                deltaMs in 0L..2_999L &&
                (decoded.timestampMs - lastLoggedFdcdTsMs) < 15_000L &&
                !decoded.isWarmupZeroCo2
            if (shouldSkipDuplicateLog) {
                skippedFdcdRepeatCount++
            } else {
                val fdcdMap = LinkedHashMap<String, Any?>()
                fdcdMap["mac"] = decoded.macAddress
                fdcdMap["frame_ctrl_hex"] = frameCtrlHex
                fdcdMap["rssi_dbm"] = decoded.rssiDbm
                fdcdMap["delta_ms"] = deltaMs
                if (skippedFdcdRepeatCount > 0) {
                    fdcdMap["rep"] = skippedFdcdRepeatCount
                }
                fdcdMap["co2_ppm"] = latestCo2Ppm
                fdcdMap["pm25_ugm3"] = latestPm25Ugm3
                fdcdMap["pm10_ugm3"] = latestPm10Ugm3
                fdcdMap["temp_c"] = latestTempC
                fdcdMap["humidity_pct"] = latestHumidityPct
                if (decoded.unknownTlvs.isNotEmpty()) {
                    fdcdMap["unknown_tlvs"] = decoded.unknownTlvs.joinToString(",") {
                        String.format(Locale.US, "0x%02X:%s", it.first, it.second)
                    }
                }
                fdcdMap["raw_hex"] = decoded.rawHex
                hwLogger.logEvent("BLE_ADV_FDCD", fdcdMap)
                lastLoggedFdcdRawHex = decoded.rawHex
                lastLoggedFdcdTsMs = decoded.timestampMs
                skippedFdcdRepeatCount = 0
            }
        }

        metadataDb.upsertMonitorDevice(decoded.macAddress, decoded.productName, "Qingping ${decoded.productName}")

        val knownPlaces = metadataDb.getKnownPlaces()
        val hasPlaces = knownPlaces.isNotEmpty()
        val (matchedPlace, effectiveWifiAccess) = wifiContextResolver.resolveForContextOrPacket(
            knownPlaces = knownPlaces,
            forceOutsidePlace = demoReplayForceOutsidePlace
        )
        val knownPlaceId = matchedPlace?.id ?: 0

        val nowSec = decoded.timestampMs / 1000L
        val transition = stateMachine.onBleAdvertisement(
            timestampEpochSec = nowSec,
            connectedKnownPlaceId = knownPlaceId,
            hasConfiguredKnownPlaces = hasPlaces,
            wifiIdentityAccessState = effectiveWifiAccess
        )
        applyStateTransition(transition, nowSec)

        // Write sample to constant-size .aqlring binary buffer once NDIR CO2 warmup is complete
        if (decoded.hasEnvironmentalMetrics && latestCo2Ppm > 0) {
            val sampleLocalDate = Instant.ofEpochSecond(nowSec).atZone(ZoneId.systemDefault()).toLocalDate()
            if (lastFinalizedLocalDate != sampleLocalDate) {
                DailySummaryEngine.finalizeCompletedRingDays(ringStore, metadataDb, deviceId = 1L, today = sampleLocalDate)
                lastFinalizedLocalDate = sampleLocalDate
            }
            movementCollector.refreshEffectiveSpeed()
            val latestSpeedSource = movementCollector.latestSpeedSource
            val recordSpeed = transition.activeKnownPlaceId == 0 &&
                (transition.shouldRunGps || latestSpeedSource == StepMovementEstimator.SpeedSource.STEP_CADENCE)
            val recordedGpsAccuracy = if (
                recordSpeed &&
                transition.shouldRunGps &&
                latestSpeedSource != StepMovementEstimator.SpeedSource.STEP_CADENCE
            ) {
                movementCollector.latestGpsAccuracyM
            } else {
                null
            }
            ringStore.writeSample(
                AqlRingBufferStore.RawSampleInput(
                    timestampEpochSec = nowSec,
                    knownPlaceId = transition.activeKnownPlaceId,
                    co2Ppm = latestCo2Ppm,
                    pm25Ugm3 = latestPm25Ugm3,
                    pm10Ugm3 = latestPm10Ugm3,
                    tempC = latestTempC,
                    humidityPct = latestHumidityPct,
                    batteryPct = latestBatteryPct,
                    rssiDbm = decoded.rssiDbm,
                    speedMps = if (recordSpeed) movementCollector.latestSpeedMps else null,
                    gpsAccuracyM = recordedGpsAccuracy
                )
            )
            rollingAverageTracker.addSample(nowSec, latestCo2Ppm, latestPm25Ugm3)
            activeExcursionId?.let { excId ->
                recordActiveExcursionSampleAndPersistIfDue(excId, nowSec)
            }
            val alertActions = alertEvaluator.evaluateSample(nowSec, latestCo2Ppm, latestPm25Ugm3, latestBatteryPct)
            notificationManager.dispatchAlertNotifications(alertActions)

            if (!isSyntheticDemo) {
                val normalizedBleMac = CompanionDeviceHelper.normalizeBluetoothMac(overTheAirBleAddress)
                if (normalizedBleMac != null) {
                    val resolvedName = advertisedDeviceName?.trim()?.takeIf { it.isNotEmpty() }
                        ?: decoded.productName
                    lastLiveTelemetryBleAddress = normalizedBleMac
                    lastLiveTelemetryDeviceName = resolvedName
                    lastLiveTelemetryBleMs = decoded.timestampMs
                    notificationManager.maybePostCompanionLinkSuggestionNotification(
                        bleAddress = normalizedBleMac,
                        monitorName = resolvedName,
                        hasLinkedCompanionDevice = hasLinkedCompanionDevice,
                        onCompanionLinkedDetected = { hasLinkedCompanionDevice = true }
                    )
                }
            }
        }

        notificationManager.updateOngoingForegroundNotification()
        notifyListeners()
    }

    private fun applyStateTransition(
        transition: ExcursionStateMachine.TransitionOutput,
        nowEpochSec: Long
    ) {
        val hadActiveExcursion = activeExcursionId != null
        if (transition.startedNewExcursion && activeExcursionId == null) {
            resetActiveExcursionEndTracking()
            val startSec = transition.startedExcursionStartEpochSec ?: nowEpochSec
            val formattedStart = tripDefaultTitleFormatter.format(
                Instant.ofEpochSecond(startSec).atZone(ZoneId.systemDefault())
            )
            val title = getString(R.string.trip_default_title, formattedStart)
            val exc = metadataDb.startExcursion(
                deviceId = 1L,
                startEpochSec = startSec,
                title = title,
                isManual = transition.startedByManualOverride
            )
            if (nowEpochSec > startSec) {
                metadataDb.updateOngoingExcursionEnd(exc.id, nowEpochSec, closeExcursion = false)
                lastPersistedExcursionEndEpochSec = nowEpochSec
                activeExcursionLatestSampleEpochSec = nowEpochSec
            } else {
                lastPersistedExcursionEndEpochSec = startSec
                activeExcursionLatestSampleEpochSec = startSec
            }
            lastPersistedExcursionEndId = exc.id
            activeExcursionId = exc.id
            pendingBlipCleanupAfterEpochSec = null
            gattSessionController.onExcursionStarted(System.currentTimeMillis())
        } else if (transition.closedExcursion && activeExcursionId != null) {
            val closeEndSec = transition.closedExcursionEndEpochSec ?: nowEpochSec
            metadataDb.updateOngoingExcursionEnd(
                activeExcursionId!!,
                closeEndSec,
                closeExcursion = true,
                ringStore = ringStore
            )
            metadataDb.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowEpochSec)
            pendingBlipCleanupAfterEpochSec =
                nowEpochSec + MetadataDatabase.MICRO_EXCURSION_COALESCE_GAP_SEC + 1L
            activeExcursionId = null
            resetActiveExcursionEndTracking()
            if (hadActiveExcursion && transition.closedAutoTripDueToRestrictedWifi) {
                notificationManager.postRestrictedWifiTripInterruptedNotification()
            }
        }

        if (transition.clearManualTripEndSuggestion) {
            notificationManager.cancelManualTripStopSuggestionNotification()
        } else if (transition.suggestManualTripEndPlaceId != null) {
            notificationManager.postManualTripStopSuggestionNotification(transition.suggestManualTripEndPlaceId)
        }

        if (transition.shouldRunGps) {
            movementCollector.startGpsCollection()
        } else {
            movementCollector.stopGpsCollection()
        }

        if (transition.currentState == ExcursionStateMachine.CollectorState.FIELD_EXCURSION_ACTIVE) {
            movementCollector.startStepCollection()
        } else {
            movementCollector.stopStepCollection()
        }

        if (transition.currentState == ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE) {
            isPassiveBroadcastConfirmed = false
            if (idleOutOfRangeSinceMs == null) {
                idleOutOfRangeSinceMs = System.currentTimeMillis()
            }
            notificationManager.dispatchAlertNotifications(alertEvaluator.onOutOfRange())
        } else {
            idleOutOfRangeSinceMs = null
        }

        gattSessionController.onSignalGapCheck(transition.currentState, System.currentTimeMillis())
        gattSessionController.manageGattMode(transition.effectiveBleMode)
        bleScanController.syncBleScanModeIfNeeded()
    }

    fun refreshStepSensorRegistration() {
        if (stateMachine.currentState == ExcursionStateMachine.CollectorState.FIELD_EXCURSION_ACTIVE) {
            movementCollector.startStepCollection()
        } else {
            movementCollector.stopStepCollection()
        }
        movementCollector.refreshEffectiveSpeed()
        notificationManager.updateOngoingForegroundNotification()
        notifyListeners()
    }

    private fun startForegroundWithCurrentType(startReason: String = "activity"): Boolean {
        val prevLocationCap = hasLocationForegroundCapability
        val key = notificationManager.buildStatusNotificationKey()
        val notification = notificationManager.buildStatusNotification(key)
        val shouldIncludeLocation = shouldRequestLocationForegroundServiceType(
            hasFineLocation = hasFineLocationPermission(this),
            hasBackgroundLocation = hasBackgroundLocationPermission(this),
            hasBoundUiClients = boundClientCount > 0 || listeners.isNotEmpty(),
            startReason = startReason,
            alreadyHasLocationForegroundCapability = hasLocationForegroundCapability
        )
        if (!shouldIncludeLocation) {
            hasLocationForegroundCapability = false
            if (prevLocationCap != hasLocationForegroundCapability) {
                wifiContextResolver.invalidateCache()
            }
            if (hasFineLocationPermission(this) && lastLoggedLocationFgsFallbackReason != startReason) {
                lastLoggedLocationFgsFallbackReason = startReason
                hwLogger.logEvent(
                    "FGS_LOCATION_FALLBACK",
                    mapOf(
                        "reason" to startReason,
                        "has_fine_location" to true,
                        "has_bg_location" to hasBackgroundLocationPermission(this),
                        "error" to "deferred_without_bg_location"
                    )
                )
            }
            return try {
                startForeground(
                    NOTIFICATION_ID_FOREGROUND,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
                notificationManager.markStatusNotificationPosted(key)
                true
            } catch (fallbackErr: Exception) {
                hwLogger.logEvent(
                    "FGS_START_FAILED",
                    mapOf(
                        "reason" to startReason,
                        "first_error" to "deferred_without_bg_location",
                        "fallback_error" to "${fallbackErr.javaClass.simpleName}: ${fallbackErr.message}"
                    )
                )
                false
            }
        }

        // Include FOREGROUND_SERVICE_TYPE_LOCATION when eligible so Android 14+ allows starting
        // LocationManager updates later when walking out of a Saved Wi-Fi Place with the phone in
        // a pocket. Actual GPS hardware polling remains 0 mW until startGpsCollection() runs.
        val fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        try {
            startForeground(NOTIFICATION_ID_FOREGROUND, notification, fgsType)
            hasLocationForegroundCapability = true
            if (prevLocationCap != hasLocationForegroundCapability) {
                wifiContextResolver.invalidateCache()
            }
            lastLoggedLocationFgsFallbackReason = null
            notificationManager.markStatusNotificationPosted(key)
            return true
        } catch (firstErr: Exception) {
            // Fallback if location permission or background location capability is not yet available
            hasLocationForegroundCapability = false
            if (prevLocationCap != hasLocationForegroundCapability) {
                wifiContextResolver.invalidateCache()
            }
            if (lastLoggedLocationFgsFallbackReason != startReason) {
                lastLoggedLocationFgsFallbackReason = startReason
                hwLogger.logEvent(
                    "FGS_LOCATION_FALLBACK",
                    mapOf(
                        "reason" to startReason,
                        "has_fine_location" to hasFineLocationPermission(this),
                        "has_bg_location" to hasBackgroundLocationPermission(this),
                        "error" to "${firstErr.javaClass.simpleName}: ${firstErr.message}"
                    )
                )
            }
            try {
                startForeground(
                    NOTIFICATION_ID_FOREGROUND,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
                notificationManager.markStatusNotificationPosted(key)
                return true
            } catch (fallbackErr: Exception) {
                hwLogger.logEvent(
                    "FGS_START_FAILED",
                    mapOf(
                        "reason" to startReason,
                        "first_error" to "${firstErr.javaClass.simpleName}: ${firstErr.message}",
                        "fallback_error" to "${fallbackErr.javaClass.simpleName}: ${fallbackErr.message}"
                    )
                )
                return false
            }
        }
    }

    fun toggleDemoStream(): Boolean = getOrCreateDemoSeeder().toggleDemoStream()

    fun stopDemoStream() {
        ServicePreferences.setDemoStreamEnabled(this, false)
        demoSeederInstance?.stopDemoStream(clearPersisted = false)
    }

    fun startLivePlaybackFromXlsx(
        file: File,
        startOffsetSec: Long = 0L,
        intervalMs: Long = 2_000L,
        titleOverride: String? = null,
        importPriorNotes: Boolean = false,
        clearExistingTrips: Boolean = false
    ): Boolean = getOrCreateDemoSeeder().startLivePlaybackFromXlsx(
        file = file,
        startOffsetSec = startOffsetSec,
        intervalMs = intervalMs,
        titleOverride = titleOverride,
        importPriorNotes = importPriorNotes,
        clearExistingTrips = clearExistingTrips
    )

    fun seedDemoNowDashboard() {
        getOrCreateDemoSeeder().seedDemoNowDashboard()
    }

    /**
     * Imports a 4-sheet AirSlice XLSX workbook (either preserving original timestamps as a pinned
     * excursion or time-shifted to `now` for Demo Data replay).
     */
    fun importExcursionFromXlsx(
        input: InputStream,
        timeShiftToNow: Boolean = false,
        titleOverride: String? = null
    ): XlsxImporter.ImportResult? {
        val parsed = XlsxImporter.parseXlsx(input)
        if (parsed.rows.isEmpty()) return null
        val result = if (timeShiftToNow) {
            getOrCreateDemoSeeder().setStreamRowsFromImport(parsed.rows)
            val nowSec = ((System.currentTimeMillis() / 1000L / 15L) * 15L) - 15L
            XlsxImporter.importTimeShiftedForDemoReplay(
                parsed = parsed,
                metadataDb = metadataDb,
                ringStore = ringStore,
                targetEndEpochSec = nowSec,
                createExcursion = true,
                importNotes = true,
                defaultHomeSsid = "ChicagoHome-5G",
                titleOverride = titleOverride
            ).also {
                reseedRollingTrackerFromRing(nowSec)
            }
        } else {
            XlsxImporter.importPreservingTimestamps(
                parsed = parsed,
                metadataDb = metadataDb,
                defaultHomeSsid = "ChicagoHome-5G",
                titleOverride = titleOverride
            )
        }
        notifyListeners()
        return result
    }

    private fun reseedRollingTrackerFromRing(nowSec: Long = System.currentTimeMillis() / 1000L) {
        val last24hSlots = ringStore.queryRange(0, nowSec - 24L * 3600L, nowSec)
        rollingAverageTracker.seedFromRingSlots(last24hSlots, nowSec)
    }

    fun ensureCompletedDaysFinalized() {
        val today = LocalDate.now()
        DailySummaryEngine.finalizeCompletedRingDays(ringStore, metadataDb, deviceId = 1L, today = today)
        lastFinalizedLocalDate = today
    }

    fun seedDemoChicagoExcursion(): Long = getOrCreateDemoSeeder().seedDemoChicagoExcursion()

    fun seedDemoHistoryCalendar(
        anchorDate: LocalDate = LocalDate.now(),
        preserveExistingUserState: Boolean = false
    ): LocalDate = getOrCreateDemoSeeder().seedDemoHistoryCalendar(
        anchorDate = anchorDate,
        preserveExistingUserState = preserveExistingUserState
    )

    private fun appendRawFrameLog(entry: String) {
        val timePrefix = rawFrameTimeFormatter.format(
            Instant.now().atZone(ZoneId.systemDefault())
        )
        if (rawFrameHistory.size >= 40) {
            rawFrameHistory.removeLast()
        }
        rawFrameHistory.addFirst("$timePrefix  $entry")
    }

    fun buildSnapshot(): LiveTelemetrySnapshot {
        val knownPlaces = metadataDb.getKnownPlaces()
        val matchedPlace = wifiContextResolver.resolveMatchedKnownPlace(knownPlaces)
        return LiveTelemetrySnapshot(
            collectorState = stateMachine.currentState,
            effectiveBleMode = stateMachine.currentEffectiveBleMode(),
            userExcursionBleMode = stateMachine.userExcursionBleMode,
            strictFdcdFilterEnabled = strictFdcdFilterEnabled,
            devConfig = devConfig,
            connectedWifiSsid = wifiContextResolver.effectiveWifiSsid(),
            connectedWifiBssid = wifiContextResolver.currentWifiBssid,
            matchedKnownPlace = matchedPlace,
            hasConfiguredKnownPlaces = knownPlaces.isNotEmpty(),
            activeExcursionId = activeExcursionId,
            lastFrame = lastSampledFrame,
            interPacketDeltaMs = lastInterPacketDeltaMs,
            mergedCo2Ppm = latestCo2Ppm,
            mergedPm25Ugm3 = latestPm25Ugm3,
            mergedPm10Ugm3 = latestPm10Ugm3,
            mergedTempC = latestTempC,
            mergedHumidityPct = latestHumidityPct,
            mergedBatteryPct = latestBatteryPct,
            isGpsActive = (movementCollector.isLocationActive && hasLocationForegroundCapability) ||
                (isDemoReplayContextOverrideActive && demoReplayIsLocationActive),
            isStepSensorActive = movementCollector.isStepSensorActive ||
                (isDemoReplayContextOverrideActive && demoReplayIsStepSensorActive),
            currentSpeedMps = movementCollector.latestSpeedMps,
            currentSpeedSource = movementCollector.latestSpeedSource,
            currentGpsAccuracyM = movementCollector.latestGpsAccuracyM,
            gattConnectionStatus = gattSessionController.gattStatusText,
            gattDiscoveredServicesLog = gattSessionController.getGattDiscoveredServicesSnapshot(),
            recentRawFramesLog = rawFrameHistory.toList(),
            isPendingWifiLossDebounce = stateMachine.isPendingWifiLossDebounce,
            hasLocationForegroundCapability = hasLocationForegroundCapability,
            wifiIdentityAccessState = stateMachine.wifiIdentityAccessState
        )
    }

    private fun notifyListeners() {
        if (listeners.isEmpty()) return
        val snap = buildSnapshot()
        for (l in listeners) {
            l(snap)
        }
    }

    data class IncompatibleStorageState(
        val dbSchemaVersion: Int? = null,
        val ringFormatVersion: Int? = null,
        val ringLayoutIncompatible: Boolean = false
    )

    companion object {
        private const val TAG = "AqlCollectorService"
        const val DEFAULT_RING_FILE_NAME = "device_1.aqlring"
        const val CHANNEL_STATUS = "aql_live_status"
        const val CHANNEL_ALERTS = "aql_threshold_alerts"
        const val CHANNEL_LIFECYCLE = "aql_lifecycle_status"
        const val CHANNEL_TRIP_SUGGESTIONS = "aql_trip_suggestions"
        const val NOTIFICATION_ID_FOREGROUND = 1000
        const val NOTIFICATION_ID_RESUME_REQUIRED = 1004
        const val NOTIFICATION_ID_MANUAL_TRIP_STOP_SUGGESTION = 1005
        const val NOTIFICATION_ID_COMPANION_LINK_SUGGESTION = 1006
        const val NOTIFICATION_ID_BG_LOCATION_TRIP_INTERRUPTED = 1007
        const val EXTRA_START_REASON = "io.github.androidaql.extra.START_REASON"
        const val ACTION_LINK_COMPANION_MONITOR = "io.github.androidaql.ACTION_LINK_COMPANION_MONITOR"
        const val ACTION_REQUEST_BACKGROUND_LOCATION = "io.github.androidaql.ACTION_REQUEST_BACKGROUND_LOCATION"
        const val EXTRA_LINK_COMPANION_BLE_ADDRESS = "io.github.androidaql.extra.LINK_COMPANION_BLE_ADDRESS"
        const val EXTRA_LINK_COMPANION_MONITOR_NAME = "io.github.androidaql.extra.LINK_COMPANION_MONITOR_NAME"
        const val XIAOMI_MIBEACON_SERVICE_UUID_STRING = "0000fe95-0000-1000-8000-00805f9b34fb"
        const val QINGPING_AIR_MONITOR_LITE_NAME = "Qingping Air Monitor Lite"
        const val ACTION_DEV_COMMAND = "net.dyfis.androidaql.DEV_COMMAND"
        const val PERIODIC_GATT_KEEPALIVE_INTERVAL_MS = 210_000L
        const val GATT_RETRY_COOLDOWN_MS = 15_000L
        const val PREF_WIFI_LOSS_DEBOUNCE_SEC = "wifi_loss_debounce_sec"
        const val PREF_USER_STOPPED_SERVICE = "user_stopped_service"
        const val PREF_PREFER_MAX_SAMPLES_ON_BATTERY = "prefer_max_samples_on_battery"
        const val PREF_BATTERY_SCAN_PROFILE = "battery_scan_profile"
        const val PREF_BG_LOCATION_AUTO_PROMPT_SUPPRESSED = "bg_location_auto_prompt_suppressed"
        const val MAX_WIFI_LOSS_DEBOUNCE_SEC = 300L
        const val ACTIVE_MONITOR_LINK_MAX_AGE_MS = 90_000L
        const val COMPANION_IDLE_SLEEP_GRACE_MS = 180_000L
        const val COMPANION_DISAPPEARED_SLEEP_GRACE_MS = 60_000L
        const val COMPANION_COLD_IDLE_SLEEP_GRACE_MS = 60_000L
        const val MIN_SCAN_MODE_SWITCH_INTERVAL_MS = 10_000L
        const val IDLE_HARDWARE_SCAN_REFRESH_MS = 15 * 60_000L
        const val COMPANION_WAKE_BOOST_WINDOW_MS = 30_000L
        const val ONGOING_EXCURSION_END_PERSIST_INTERVAL_SEC = 30L
        const val ONGOING_EXCURSION_END_PERSIST_FOREGROUND_INTERVAL_SEC = 15L
        const val WIFI_CONTEXT_FALLBACK_POLL_INTERVAL_MS = 30_000L
        const val WIFI_CONTEXT_TRANSIENT_RETRY_INTERVAL_MS = 5_000L
        const val SILENT_ALERT_UPDATE_MIN_INTERVAL_MS = 10_000L
        const val BACKGROUND_BLE_BATCH_REPORT_DELAY_MS = 10_000L
        const val BATTERY_SAVER_BLE_BATCH_REPORT_DELAY_MS = 60_000L
        const val BLE_BATCH_POST_UNBIND_GRACE_MS = 15_000L
        const val BLE_BATCH_DEDUP_WINDOW_MS = 1_000L
        const val STEP_SENSOR_BACKGROUND_BATCH_LATENCY_US = 3_000_000
        const val GPS_ACTIVE_INTERVAL_MS = 5_000L
        const val GPS_STATIONARY_BACKOFF_INTERVAL_MS = 15_000L
        const val GPS_BACKGROUND_MAX_UPDATE_DELAY_MS = 15_000L
        const val GPS_STATIONARY_BACKOFF_AFTER_MS = 60_000L
        const val WATCHDOG_FAST_INTERVAL_MS = 5_000L
        const val WATCHDOG_ACTIVE_BG_INTERVAL_MS = 15_000L
        const val WATCHDOG_STATIONARY_BG_INTERVAL_MS = 30_000L

        fun chooseStepSensorReportLatencyUs(
            hasBoundUiClients: Boolean,
            sensorFifoMaxEventCount: Int
        ): Int = MovementCollector.chooseStepSensorReportLatencyUs(
            hasBoundUiClients = hasBoundUiClients,
            sensorFifoMaxEventCount = sensorFifoMaxEventCount
        )

        fun chooseGpsRequestParams(
            hasBoundUiClients: Boolean,
            isStationaryIndoors: Boolean
        ): Pair<Long, Long> = MovementCollector.chooseGpsRequestParams(
            hasBoundUiClients = hasBoundUiClients,
            isStationaryIndoors = isStationaryIndoors
        )

        fun computeNextWatchdogDelayMs(
            collectorState: ExcursionStateMachine.CollectorState,
            hasBoundUiClients: Boolean,
            isPendingWifiLossDebounce: Boolean,
            hasPendingBlipCleanup: Boolean,
            hasActiveGattOrOta: Boolean,
            isRecentCompanionWake: Boolean,
            isPendingPostUnbindTransition: Boolean
        ): Long = CollectorPolicies.computeNextWatchdogDelayMs(
            collectorState = collectorState,
            hasBoundUiClients = hasBoundUiClients,
            isPendingWifiLossDebounce = isPendingWifiLossDebounce,
            hasPendingBlipCleanup = hasPendingBlipCleanup,
            hasActiveGattOrOta = hasActiveGattOrOta,
            isRecentCompanionWake = isRecentCompanionWake,
            isPendingPostUnbindTransition = isPendingPostUnbindTransition
        )

        fun shouldApplyCompanionWakeBoost(
            wasSleepingForAbsentCompanion: Boolean,
            isBleScanning: Boolean,
            collectorState: ExcursionStateMachine.CollectorState
        ): Boolean = CollectorPolicies.shouldApplyCompanionWakeBoost(
            wasSleepingForAbsentCompanion = wasSleepingForAbsentCompanion,
            isBleScanning = isBleScanning,
            collectorState = collectorState
        )

        fun shouldPersistOngoingExcursionEnd(
            excursionId: Long,
            latestSampleEpochSec: Long,
            lastPersistedExcursionId: Long?,
            lastPersistedEpochSec: Long,
            hasBoundUiClients: Boolean,
            force: Boolean = false
        ): Boolean = CollectorPolicies.shouldPersistOngoingExcursionEnd(
            excursionId = excursionId,
            latestSampleEpochSec = latestSampleEpochSec,
            lastPersistedExcursionId = lastPersistedExcursionId,
            lastPersistedEpochSec = lastPersistedEpochSec,
            hasBoundUiClients = hasBoundUiClients,
            force = force
        )

        fun shouldRefreshWifiContextOnPacket(
            hasCachedContext: Boolean,
            hasRegisteredCallback: Boolean,
            cachedAccessState: ExcursionStateMachine.WifiIdentityAccessState?,
            msSinceLastResolve: Long
        ): Boolean = WifiContextResolver.shouldRefreshWifiContextOnPacket(
            hasCachedContext = hasCachedContext,
            hasRegisteredCallback = hasRegisteredCallback,
            cachedAccessState = cachedAccessState,
            msSinceLastResolve = msSinceLastResolve
        )

        fun shouldPostStatusNotificationUpdate(
            previousKey: StatusNotificationKey?,
            newKey: StatusNotificationKey,
            isScreenInteractive: Boolean,
            force: Boolean = false
        ): Boolean = ServiceNotificationManager.shouldPostStatusNotificationUpdate(
            previousKey = previousKey,
            newKey = newKey,
            isScreenInteractive = isScreenInteractive,
            force = force
        )

        fun shouldPostSilentAlertUpdate(
            isScreenInteractive: Boolean,
            msSinceLastSilentUpdate: Long
        ): Boolean = ServiceNotificationManager.shouldPostSilentAlertUpdate(
            isScreenInteractive = isScreenInteractive,
            msSinceLastSilentUpdate = msSinceLastSilentUpdate
        )

        @Volatile
        var instance: AqlCollectorService? = null
            private set

        fun hasBluetoothScanPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED

        fun hasFineLocationPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

        fun hasBackgroundLocationPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

        fun shouldAllowGpsCollection(
            hasFineLocation: Boolean,
            hasLocationForegroundCapability: Boolean
        ): Boolean = MovementCollector.shouldAllowGpsCollection(
            hasFineLocation = hasFineLocation,
            hasLocationForegroundCapability = hasLocationForegroundCapability
        )

        fun needsBackgroundLocationUpgrade(
            hasFineLocation: Boolean,
            hasBackgroundLocation: Boolean
        ): Boolean = WifiContextResolver.needsBackgroundLocationUpgrade(
            hasFineLocation = hasFineLocation,
            hasBackgroundLocation = hasBackgroundLocation
        )

        fun isBackgroundLocationAutoPromptSuppressed(context: Context): Boolean =
            ServicePreferences.isBackgroundLocationAutoPromptSuppressed(context)

        fun setBackgroundLocationAutoPromptSuppressed(context: Context, suppressed: Boolean) =
            ServicePreferences.setBackgroundLocationAutoPromptSuppressed(context, suppressed)

        fun shouldShowBackgroundLocationStatusAction(
            wifiIdentityAccessState: ExcursionStateMachine.WifiIdentityAccessState,
            hasFineLocation: Boolean,
            hasBackgroundLocation: Boolean
        ): Boolean = WifiContextResolver.shouldShowBackgroundLocationStatusAction(
            wifiIdentityAccessState = wifiIdentityAccessState,
            hasFineLocation = hasFineLocation,
            hasBackgroundLocation = hasBackgroundLocation
        )

        fun shouldShowAutoBackgroundLocationPrompt(
            encounteredRestriction: Boolean,
            hasFineLocation: Boolean,
            hasBackgroundLocation: Boolean,
            isPromptSuppressed: Boolean,
            isDemoOrScreenshotMode: Boolean
        ): Boolean = WifiContextResolver.shouldShowAutoBackgroundLocationPrompt(
            encounteredRestriction = encounteredRestriction,
            hasFineLocation = hasFineLocation,
            hasBackgroundLocation = hasBackgroundLocation,
            isPromptSuppressed = isPromptSuppressed,
            isDemoOrScreenshotMode = isDemoOrScreenshotMode
        )

        fun shouldRequestLocationForegroundServiceType(
            hasFineLocation: Boolean,
            hasBackgroundLocation: Boolean,
            hasBoundUiClients: Boolean,
            startReason: String,
            alreadyHasLocationForegroundCapability: Boolean
        ): Boolean = CollectorPolicies.shouldRequestLocationForegroundServiceType(
            hasFineLocation = hasFineLocation,
            hasBackgroundLocation = hasBackgroundLocation,
            hasBoundUiClients = hasBoundUiClients,
            startReason = startReason,
            alreadyHasLocationForegroundCapability = alreadyHasLocationForegroundCapability
        )

        fun parseWifiIdentity(rawSsid: String?, rawBssid: String?): WifiNetworkIdentity =
            WifiContextResolver.parseWifiIdentity(rawSsid, rawBssid)

        fun resolveWifiContext(
            activeNetworks: Collection<WifiNetworkIdentity>,
            fallbackIdentity: WifiNetworkIdentity?,
            hasActiveWifiTransport: Boolean,
            canReadWifiIdentityInCurrentState: Boolean
        ): ResolvedWifiContext = WifiContextResolver.resolveWifiContext(
            activeNetworks = activeNetworks,
            fallbackIdentity = fallbackIdentity,
            hasActiveWifiTransport = hasActiveWifiTransport,
            canReadWifiIdentityInCurrentState = canReadWifiIdentityInCurrentState
        )

        @Volatile
        var lastIncompatibleStorageState: IncompatibleStorageState? = null
            private set

        internal fun clearLastIncompatibleStorageStateForTesting() {
            lastIncompatibleStorageState = null
        }

        fun findIncompatibleNewerStorage(
            context: Context,
            dbName: String = MetadataDatabase.DB_NAME,
            ringFile: File = File(context.filesDir, DEFAULT_RING_FILE_NAME)
        ): IncompatibleStorageState? {
            val newerDb = MetadataDatabase.findUnsupportedNewerSchemaVersion(context, dbName)
            val incompatibleRing = AqlRingBufferStore.findIncompatibleRingHeader(ringFile)
            val newerRingVersion = incompatibleRing?.takeIf { !it.isUnsupportedLayout }?.formatVersion
            val ringLayoutIncompatible = incompatibleRing?.isUnsupportedLayout == true
            return if (newerDb != null || newerRingVersion != null || ringLayoutIncompatible) {
                IncompatibleStorageState(
                    dbSchemaVersion = newerDb,
                    ringFormatVersion = newerRingVersion,
                    ringLayoutIncompatible = ringLayoutIncompatible
                )
            } else {
                null
            }
        }

        fun buildAutoStartIntent(context: Context, reason: String): Intent =
            Intent(context, AqlCollectorService::class.java).apply {
                putExtra(EXTRA_START_REASON, reason)
            }

        fun tryAutoStartService(context: Context, reason: String): Boolean {
            if (findIncompatibleNewerStorage(context) != null || lastIncompatibleStorageState != null) {
                return false
            }
            val current = instance
            if (current != null && !current.isSleepingForAbsentCompanion) return true
            if (!hasBluetoothScanPermission(context)) return false
            return try {
                ContextCompat.startForegroundService(context, buildAutoStartIntent(context, reason))
                true
            } catch (_: ForegroundServiceStartNotAllowedException) {
                postResumeRequiredNotification(context, reason)
                false
            } catch (_: SecurityException) {
                postResumeRequiredNotification(context, reason)
                false
            } catch (_: IllegalStateException) {
                postResumeRequiredNotification(context, reason)
                false
            }
        }

        fun isUserStoppedService(context: Context): Boolean =
            ServicePreferences.isUserStoppedService(context)

        fun setUserStoppedService(context: Context, stopped: Boolean) =
            ServicePreferences.setUserStoppedService(context, stopped)

        fun shouldShowStopNotificationAction(hasActiveExcursion: Boolean): Boolean =
            CollectorPolicies.shouldShowStopNotificationAction(hasActiveExcursion)

        fun shouldAllowCompanionAutoWake(isUserStopped: Boolean): Boolean =
            CollectorPolicies.shouldAllowCompanionAutoWake(isUserStopped)

        fun onCompanionDeviceAppeared(context: Context, reason: String) {
            if (findIncompatibleNewerStorage(context) != null || lastIncompatibleStorageState != null) return
            if (!shouldAllowCompanionAutoWake(isUserStoppedService(context))) return
            val active = instance
            if (active != null && !active.isSleepingForAbsentCompanion) {
                active.mainHandler.post {
                    if (active.isSleepingForAbsentCompanion) {
                        tryAutoStartService(context, reason)
                    } else {
                        active.onCompanionPresenceChanged(appeared = true, reason = reason)
                    }
                }
                return
            }
            tryAutoStartService(context, reason)
        }

        fun onCompanionDeviceDisappeared(reason: String) {
            instance?.let { svc ->
                svc.mainHandler.post {
                    svc.onCompanionPresenceChanged(appeared = false, reason = reason)
                }
            }
        }

        fun shouldSleepForAbsentCompanion(input: CompanionIdleSleepInput): Boolean =
            CollectorPolicies.shouldSleepForAbsentCompanion(input)

        fun chooseBleScanMode(
            strictFdcdFilterEnabled: Boolean,
            collectorState: ExcursionStateMachine.CollectorState,
            hasActiveGattOrOta: Boolean,
            needsActiveUnprovisionedGattDiscovery: Boolean,
            isRecentCompanionWake: Boolean,
            isExternalPowerConnected: Boolean = false,
            batteryScanProfile: BatteryScanProfile = BatteryScanProfile.BALANCED,
            hasBoundUiClients: Boolean = false
        ): Int = BleScanController.chooseBleScanMode(
            strictFdcdFilterEnabled = strictFdcdFilterEnabled,
            collectorState = collectorState,
            hasActiveGattOrOta = hasActiveGattOrOta,
            needsActiveUnprovisionedGattDiscovery = needsActiveUnprovisionedGattDiscovery,
            isRecentCompanionWake = isRecentCompanionWake,
            isExternalPowerConnected = isExternalPowerConnected,
            batteryScanProfile = batteryScanProfile,
            hasBoundUiClients = hasBoundUiClients
        )

        fun shouldIncludeFe95ScanFilter(
            hasActiveGattOrOta: Boolean,
            collectorState: ExcursionStateMachine.CollectorState,
            keepAliveStrategy: KeepAlivePayloadStrategy,
            isConfirmedPassiveBroadcast: Boolean
        ): Boolean = BleScanController.shouldIncludeFe95ScanFilter(
            hasActiveGattOrOta = hasActiveGattOrOta,
            collectorState = collectorState,
            keepAliveStrategy = keepAliveStrategy,
            isConfirmedPassiveBroadcast = isConfirmedPassiveBroadcast
        )

        fun chooseBleScanReportDelayMs(
            isOffloadedBatchingSupported: Boolean,
            strictFdcdFilterEnabled: Boolean,
            collectorState: ExcursionStateMachine.CollectorState,
            hasActiveGattOrOta: Boolean,
            needsActiveUnprovisionedGattDiscovery: Boolean,
            isRecentCompanionWake: Boolean,
            isExternalPowerConnected: Boolean,
            batteryScanProfile: BatteryScanProfile,
            hasBoundUiClients: Boolean,
            msSinceLastUiUnbind: Long,
            isConfirmedPassiveBroadcast: Boolean,
            isLocationActive: Boolean = false
        ): Long = BleScanController.chooseBleScanReportDelayMs(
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

        fun shouldFlushPendingBatchResults(
            isScanning: Boolean,
            activeReportDelayMs: Long,
            msSinceAnyResult: Long,
            msSinceLastFlush: Long
        ): Boolean = BleScanController.shouldFlushPendingBatchResults(
            isScanning = isScanning,
            activeReportDelayMs = activeReportDelayMs,
            msSinceAnyResult = msSinceAnyResult,
            msSinceLastFlush = msSinceLastFlush
        )

        fun reconstructBatchPacketWallTimeMs(
            batchReceivedWallMs: Long,
            nowElapsedNanos: Long,
            resultTimestampNanos: Long,
            maxAgeMs: Long = BleScanController.DEFAULT_BATCH_PACKET_MAX_AGE_MS
        ): Long = BleScanController.reconstructBatchPacketWallTimeMs(
            batchReceivedWallMs = batchReceivedWallMs,
            nowElapsedNanos = nowElapsedNanos,
            resultTimestampNanos = resultTimestampNanos,
            maxAgeMs = maxAgeMs
        )

        fun shouldRestartBleScan(
            isScanning: Boolean,
            strictFdcdFilterEnabled: Boolean,
            collectorState: ExcursionStateMachine.CollectorState,
            msSinceStart: Long,
            msSinceAnyResult: Long,
            activeReportDelayMs: Long = 0L
        ): String? = BleScanController.shouldRestartBleScan(
            isScanning = isScanning,
            strictFdcdFilterEnabled = strictFdcdFilterEnabled,
            collectorState = collectorState,
            msSinceStart = msSinceStart,
            msSinceAnyResult = msSinceAnyResult,
            activeReportDelayMs = activeReportDelayMs
        )

        fun buildResumeNotificationCopy(reason: String): Pair<String, String> =
            ServiceNotificationManager.buildResumeNotificationCopy(reason)

        fun buildResumeNotificationCopy(context: Context, reason: String): Pair<String, String> =
            ServiceNotificationManager.buildResumeNotificationCopy(context, reason)

        fun ensureLifecycleNotificationChannel(context: Context) =
            ServiceNotificationManager.ensureLifecycleNotificationChannel(context)

        fun postResumeRequiredNotification(context: Context, reason: String) =
            ServiceNotificationManager.postResumeRequiredNotification(context, reason)

        fun cancelResumeRequiredNotification(context: Context) =
            ServiceNotificationManager.cancelResumeRequiredNotification(context)

        fun buildCompanionLinkSuggestionCopy(monitorName: String?, bleAddress: String): Pair<String, String> =
            ServiceNotificationManager.buildCompanionLinkSuggestionCopy(monitorName, bleAddress)

        fun buildCompanionLinkSuggestionCopy(
            context: Context,
            monitorName: String?,
            bleAddress: String
        ): Pair<String, String> =
            ServiceNotificationManager.buildCompanionLinkSuggestionCopy(context, monitorName, bleAddress)

        fun cancelCompanionLinkSuggestionNotification(context: Context) =
            ServiceNotificationManager.cancelCompanionLinkSuggestionNotification(context)

        fun shouldPostRestrictedWifiTripInterruptedNotification(
            hasBackgroundLocation: Boolean,
            hasNotificationPermission: Boolean,
            isDemoOrScreenshotMode: Boolean
        ): Boolean = ServiceNotificationManager.shouldPostRestrictedWifiTripInterruptedNotification(
            hasBackgroundLocation = hasBackgroundLocation,
            hasNotificationPermission = hasNotificationPermission,
            isDemoOrScreenshotMode = isDemoOrScreenshotMode
        )

        fun cancelRestrictedWifiTripInterruptedNotification(context: Context) =
            ServiceNotificationManager.cancelRestrictedWifiTripInterruptedNotification(context)

        fun buildManualTripStopSuggestionCopy(placeLabel: String?): Pair<String, String> =
            ServiceNotificationManager.buildManualTripStopSuggestionCopy(placeLabel)

        fun buildManualTripStopSuggestionCopy(
            context: Context,
            placeLabel: String?
        ): Pair<String, String> =
            ServiceNotificationManager.buildManualTripStopSuggestionCopy(context, placeLabel)

        fun isDeveloperModeEnabled(context: Context): Boolean =
            ServicePreferences.isDeveloperModeEnabled(context)

        fun isDemoDataEnabled(context: Context): Boolean =
            ServicePreferences.isDemoDataEnabled(context)

        fun isDebugBuild(context: Context): Boolean =
            (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

        fun currentBleIdentifierMode(): BleIdentifierMode =
            BleIdentifierMode.fromBuildFlags(
                acceptRealBeacons = BuildConfig.ACCEPT_REAL_BLE_BEACONS,
                acceptTestBeacons = BuildConfig.ACCEPT_TEST_BLE_BEACONS
            )

        fun telemetryScanServiceUuidStrings(mode: BleIdentifierMode): List<String> =
            BleScanController.telemetryScanServiceUuidStrings(mode)

        fun isDevCommandAuthorized(context: Context): Boolean =
            isDebugBuild(context) || isDeveloperModeEnabled(context)

        internal fun resolveFileInsideDir(baseDir: File, relativePath: String): File? =
            DevCommandHandler.resolveFileInsideDir(baseDir, relativePath)
    }
}
