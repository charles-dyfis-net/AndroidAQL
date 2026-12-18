package io.github.androidaql.service

import android.content.Context
import android.os.Handler
import io.github.androidaql.ble.QingpingBleParser
import io.github.androidaql.engine.ExcursionStateMachine
import io.github.androidaql.engine.StepMovementEstimator
import io.github.androidaql.export.XlsxImporter
import io.github.androidaql.storage.AqlRingBufferStore
import io.github.androidaql.storage.DailySummaryEngine
import io.github.androidaql.storage.DailySummaryRecord
import io.github.androidaql.storage.ImportedSliceSpec
import io.github.androidaql.storage.KnownPlace
import io.github.androidaql.storage.MetadataDatabase
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * Lazy-instantiated demo telemetry streamer, XLSX live-playback engine, and synthetic calendar/dashboard
 * seeder. Production sessions that never trigger demo mode or dev playback never allocate this class.
 */
internal class DemoReplayAndSeeder(
    private val context: Context,
    private val mainHandler: Handler,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        val metadataDb: MetadataDatabase
        val ringStore: AqlRingBufferStore
        val stateMachine: ExcursionStateMachine
        fun detachActiveExcursionIfMatching(excursionId: Long)
        fun setActiveExcursionFromReplay(excursionId: Long, nowBucketSec: Long)
        fun setFakeWifiSsidOverride(ssid: String?)
        fun setManualKnownPlaceOverride(knownPlaceId: Int, refreshWifi: Boolean = false)
        fun setRawWifiSsidIfBlank(ssid: String)
        fun reseedRollingTrackerFromRing(nowSec: Long)
        fun refreshEffectiveSpeed()
        fun updateOngoingForegroundNotification(force: Boolean)
        fun notifyListeners()
        fun handleDecodedFrame(decoded: QingpingBleParser.DecodedQingpingFrame, isSyntheticDemo: Boolean)
        fun importExcursionFromXlsx(
            input: InputStream,
            timeShiftToNow: Boolean,
            titleOverride: String?
        ): XlsxImporter.ImportResult?
    }

    var isDemoStreamRunning: Boolean = false
        private set
    private var demoTickCounter: Int = 0
    private var demoStreamRows: List<XlsxImporter.ParsedSampleRow> = emptyList()
    private var demoStreamIntervalMs: Long = 3_000L
    var isDemoReplayContextOverrideActive: Boolean = false
        private set
    var demoReplayForceOutsidePlace: Boolean = false
        private set
    var demoReplaySpeedMps: Float? = null
        private set
    var demoReplayGpsAccuracyM: Float? = null
        private set
    var demoReplaySpeedSource: StepMovementEstimator.SpeedSource? = null
        private set
    var demoReplayIsLocationActive: Boolean = false
        private set
    var demoReplayIsStepSensorActive: Boolean = false
        private set

    private val demoStreamRunnable = object : Runnable {
        override fun run() {
            if (!isDemoStreamRunning) return
            emitNextDemoReplayFrame()
            if (isDemoStreamRunning) {
                mainHandler.postDelayed(this, demoStreamIntervalMs)
            }
        }
    }

    fun setStreamRowsFromImport(rows: List<XlsxImporter.ParsedSampleRow>) {
        demoStreamRows = rows
        demoTickCounter = 0
    }

    /**
     * Generates a realistic 75-minute Downtown Chicago excursion (CTA Bus -> Loop Coffee Shop
     * with urban canyon GPS multipath -> Bookshop -> Return Transit) so the user can test
     * retrospective session slicing, shared dividers, and XLSX export immediately.
     */
    fun startDemoStream(persist: Boolean = true): Boolean {
        demoStreamIntervalMs = 3_000L
        isDemoReplayContextOverrideActive = false
        demoReplayForceOutsidePlace = false
        demoReplaySpeedMps = null
        demoReplayGpsAccuracyM = null
        demoReplaySpeedSource = null
        demoReplayIsLocationActive = false
        demoReplayIsStepSensorActive = false
        isDemoStreamRunning = true
        if (persist) {
            ServicePreferences.setDemoStreamEnabled(context, true)
        }
        mainHandler.removeCallbacks(demoStreamRunnable)
        mainHandler.post(demoStreamRunnable)
        callbacks.refreshEffectiveSpeed()
        callbacks.updateOngoingForegroundNotification(true)
        callbacks.notifyListeners()
        return true
    }

    fun toggleDemoStream(): Boolean = if (isDemoStreamRunning) {
        stopDemoStream()
        false
    } else {
        startDemoStream(persist = true)
    }

    fun stopDemoStream(clearPersisted: Boolean = true) {
        val wasRunning = isDemoStreamRunning
        val hadOverride = isDemoReplayContextOverrideActive || demoReplayForceOutsidePlace
        isDemoStreamRunning = false
        demoStreamIntervalMs = 3_000L
        isDemoReplayContextOverrideActive = false
        demoReplayForceOutsidePlace = false
        demoReplaySpeedMps = null
        demoReplayGpsAccuracyM = null
        demoReplaySpeedSource = null
        demoReplayIsLocationActive = false
        demoReplayIsStepSensorActive = false
        if (clearPersisted) {
            ServicePreferences.setDemoStreamEnabled(context, false)
        }
        mainHandler.removeCallbacks(demoStreamRunnable)
        if (wasRunning || hadOverride) {
            callbacks.refreshEffectiveSpeed()
            callbacks.updateOngoingForegroundNotification(true)
            callbacks.notifyListeners()
        }
    }

    private fun ensureDemoStreamRows(): List<XlsxImporter.ParsedSampleRow> {
        if (demoStreamRows.isEmpty()) {
            demoStreamRows = context.assets.open("demo/sample_trip.xlsx").use { input ->
                XlsxImporter.parseXlsx(input).rows
            }
        }
        return demoStreamRows
    }

    private fun ensureKnownPlaceByLabel(label: String): KnownPlace {
        val clean = label.ifBlank { "Home" }
        callbacks.metadataDb.getKnownPlaces().firstOrNull { it.label.equals(clean, ignoreCase = true) }?.let { return it }
        val ssid = if (clean.equals("Home", ignoreCase = true)) "Home-5G" else "$clean-WiFi"
        return callbacks.metadataDb.createKnownPlaceWithWifi(clean, ssid, "AA:BB:CC:11:22:33")
    }

    private fun applyDemoReplayRowContext(row: XlsxImporter.ParsedSampleRow) {
        val slot = row.slot
        val isStationary = row.contextState == "STATIONARY_KNOWN_AP" || row.knownPlaceLabel.isNotBlank()
        if (isStationary) {
            val place = ensureKnownPlaceByLabel(row.knownPlaceLabel.ifBlank { "Home" })
            callbacks.setManualKnownPlaceOverride(place.id)
            demoReplayForceOutsidePlace = false
            demoReplaySpeedMps = null
            demoReplayGpsAccuracyM = null
            demoReplaySpeedSource = StepMovementEstimator.SpeedSource.NONE
            demoReplayIsLocationActive = false
            demoReplayIsStepSensorActive = false
        } else {
            callbacks.setManualKnownPlaceOverride(0)
            demoReplayForceOutsidePlace = true
            demoReplaySpeedMps = slot.speedMps
            demoReplayGpsAccuracyM = slot.gpsAccuracyM
            when {
                slot.gpsAccuracyM != null -> {
                    demoReplaySpeedSource = StepMovementEstimator.SpeedSource.GPS
                    demoReplayIsLocationActive = true
                    demoReplayIsStepSensorActive = true
                }
                slot.speedMps != null -> {
                    demoReplaySpeedSource = StepMovementEstimator.SpeedSource.STEP_CADENCE
                    demoReplayIsLocationActive = false
                    demoReplayIsStepSensorActive = true
                }
                else -> {
                    demoReplaySpeedSource = StepMovementEstimator.SpeedSource.NONE
                    demoReplayIsLocationActive = true
                    demoReplayIsStepSensorActive = true
                }
            }
        }
        callbacks.refreshEffectiveSpeed()
    }

    private fun emitNextDemoReplayFrame() {
        val rows = ensureDemoStreamRows()
        if (rows.isEmpty()) return
        if (isDemoReplayContextOverrideActive && demoTickCounter >= rows.size) {
            stopDemoStream()
            return
        }
        val row = rows[demoTickCounter % rows.size]
        demoTickCounter++
        if (isDemoReplayContextOverrideActive) {
            applyDemoReplayRowContext(row)
        }
        val slot = row.slot
        val decoded = buildSyntheticCgdn1Frame(
            co2Ppm = slot.co2PpmMean,
            pm25Ugm3 = slot.pm25Mean.roundToInt(),
            pm10Ugm3 = slot.pm10Mean.roundToInt(),
            tempX10 = slot.tempCMeanX10,
            humX10 = slot.humidityMeanX10,
            batteryPct = if (slot.batteryPctLast in 0..100) slot.batteryPctLast else 88,
            rssiDbm = if (slot.rssiDbmLast > -128) slot.rssiDbmLast else -58
        ) ?: return
        callbacks.handleDecodedFrame(decoded, true)
    }

    /**
     * Pre-warms the ring buffer and active trip from an `.xlsx` recording up to [startOffsetSec],
     * then streams subsequent rows live while mirroring movement speed, GPS/step flags, and
     * status notifications for deterministic demos and screen captures.
     */
    fun startLivePlaybackFromXlsx(
        file: File,
        startOffsetSec: Long = 0L,
        intervalMs: Long = 2_000L,
        titleOverride: String? = null,
        importPriorNotes: Boolean = false,
        clearExistingTrips: Boolean = false
    ): Boolean {
        if (!file.isFile) return false
        val parsed = runCatching { file.inputStream().use { XlsxImporter.parseXlsx(it) } }.getOrNull()
            ?: return false
        if (parsed.rows.isEmpty()) return false

        stopDemoStream()
        val metadataDb = callbacks.metadataDb
        val ringStore = callbacks.ringStore
        val startIdx = XlsxImporter.findStartIndexForOffset(parsed.rows, startOffsetSec)
        val nowBucketSec = (System.currentTimeMillis() / 1000L / 15L) * 15L
        val deltaSec = nowBucketSec - parsed.rows[startIdx].slot.bucketEpochSec
        val shifted = parsed.shiftBy(deltaSec)

        if (clearExistingTrips) {
            for (exc in metadataDb.getExcursions()) {
                callbacks.detachActiveExcursionIfMatching(exc.id)
                metadataDb.deleteExcursion(exc.id)
            }
            for (note in metadataDb.getTimelineNotesInRange(0L, Long.MAX_VALUE)) {
                metadataDb.deleteTimelineNote(note.id)
            }
        }
        if (metadataDb.getKnownPlaces().isEmpty()) {
            ensureKnownPlaceByLabel("Home")
        }

        val dev = metadataDb.upsertMonitorDevice(
            macAddress = shifted.deviceMac,
            modelCode = "CGDN1 (0x0E)",
            nickname = shifted.deviceNickname
        )
        val placesByLabel = metadataDb.getKnownPlaces().associateBy { it.label }.toMutableMap()
        for (i in 0..startIdx) {
            val row = shifted.rows[i]
            val isStationary = row.contextState == "STATIONARY_KNOWN_AP" || row.knownPlaceLabel.isNotBlank()
            val placeId = if (isStationary) {
                val lbl = row.knownPlaceLabel.ifBlank { "Home" }
                placesByLabel.getOrPut(lbl) { ensureKnownPlaceByLabel(lbl) }.id
            } else {
                0
            }
            ringStore.writeSlot(row.slot.copy(knownPlaceId = placeId))
        }

        if (importPriorNotes) {
            for (n in shifted.notes) {
                if (n.timestampEpochSec < nowBucketSec) {
                    metadataDb.addTimelineNote(n.timestampEpochSec, n.text, n.createdEpochSec)
                }
            }
        }

        callbacks.stateMachine.reset()
        val startRow = shifted.rows[startIdx]
        val startStationary = startRow.contextState == "STATIONARY_KNOWN_AP" || startRow.knownPlaceLabel.isNotBlank()
        if (!startStationary) {
            val excTitle = titleOverride?.takeIf { it.isNotBlank() } ?: shifted.excursionTitle
            val exc = metadataDb.startExcursion(
                deviceId = dev.id,
                startEpochSec = shifted.rows.first().slot.bucketEpochSec,
                title = excTitle,
                isManual = false
            )
            metadataDb.updateOngoingExcursionEnd(exc.id, nowBucketSec, closeExcursion = false)
            callbacks.setActiveExcursionFromReplay(exc.id, nowBucketSec)
            callbacks.setManualKnownPlaceOverride(0)
            demoReplayForceOutsidePlace = true
            callbacks.stateMachine.onBleAdvertisement(
                timestampEpochSec = nowBucketSec - 15L,
                connectedKnownPlaceId = 0,
                hasConfiguredKnownPlaces = true
            )
        } else {
            val place = ensureKnownPlaceByLabel(startRow.knownPlaceLabel.ifBlank { "Home" })
            callbacks.setManualKnownPlaceOverride(place.id)
            demoReplayForceOutsidePlace = false
            callbacks.stateMachine.onBleAdvertisement(
                timestampEpochSec = nowBucketSec - 15L,
                connectedKnownPlaceId = place.id,
                hasConfiguredKnownPlaces = true
            )
        }

        demoStreamRows = shifted.rows
        demoTickCounter = startIdx
        demoStreamIntervalMs = intervalMs.coerceIn(500L, 15_000L)
        isDemoReplayContextOverrideActive = true
        isDemoStreamRunning = true
        mainHandler.post(demoStreamRunnable)
        return true
    }

    /**
     * Populates a deterministic, privacy-safe live "Now" dashboard state at Saved Place "Home"
     * (`ChicagoHome-5G`) by replaying `assets/demo/sample_now_stationary.xlsx` time-shifted to `now`.
     */
    fun seedDemoNowDashboard() {
        val metadataDb = callbacks.metadataDb
        val ringStore = callbacks.ringStore
        for (exc in metadataDb.getExcursions()) {
            callbacks.detachActiveExcursionIfMatching(exc.id)
            metadataDb.deleteExcursion(exc.id)
        }
        val places = metadataDb.getKnownPlaces()
        val homePlace = places.firstOrNull { it.label == "Home" }
            ?: places.firstOrNull()
            ?: metadataDb.createKnownPlaceWithWifi("Home", "ChicagoHome-5G", "AA:BB:CC:11:22:33")
        callbacks.setRawWifiSsidIfBlank("ChicagoHome-5G")
        callbacks.setFakeWifiSsidOverride("ChicagoHome-5G")
        callbacks.setManualKnownPlaceOverride(homePlace.id, refreshWifi = true)

        val nowMs = System.currentTimeMillis()
        val nowSec = (nowMs / 1000L / 15L) * 15L
        val parsed = context.assets.open("demo/sample_now_stationary.xlsx").use { input ->
            XlsxImporter.parseXlsx(input)
        }
        val result = XlsxImporter.importTimeShiftedForDemoReplay(
            parsed = parsed,
            metadataDb = metadataDb,
            ringStore = ringStore,
            targetEndEpochSec = nowSec,
            createExcursion = false,
            importNotes = false,
            defaultHomeSsid = "ChicagoHome-5G"
        )
        val lastSlot = result.lastRow?.slot ?: return
        callbacks.reseedRollingTrackerFromRing(nowSec)
        val decoded = buildSyntheticCgdn1Frame(
            co2Ppm = lastSlot.co2PpmMean,
            pm25Ugm3 = lastSlot.pm25Mean.roundToInt(),
            pm10Ugm3 = lastSlot.pm10Mean.roundToInt(),
            tempX10 = lastSlot.tempCMeanX10,
            humX10 = lastSlot.humidityMeanX10,
            batteryPct = if (lastSlot.batteryPctLast in 0..100) lastSlot.batteryPctLast else 100,
            rssiDbm = if (lastSlot.rssiDbmLast > -128) lastSlot.rssiDbmLast else -54,
            timestampMs = nowMs
        ) ?: return
        callbacks.handleDecodedFrame(decoded, true)
    }

    fun seedDemoChicagoExcursion(): Long {
        val metadataDb = callbacks.metadataDb
        if (metadataDb.getKnownPlaces().isEmpty()) {
            metadataDb.createKnownPlaceWithWifi("Home", "ChicagoHome-5G", "AA:BB:CC:11:22:33")
        }
        return context.assets.open("demo/sample_trip.xlsx").use { input ->
            callbacks.importExcursionFromXlsx(input, true, null)?.excursionId ?: 0L
        }
    }

    /**
     * Populates ~42 days of realistic synthetic history spanning >1 month back plus inside the
     * 14-day `.aqlring` retention window, a pinned trip >14 days ago, and 15s `.aqlring` telemetry
     * for the showcase cooking-spike day (`anchorDate - 2`) and today.
     *
     * When [preserveExistingUserState] is true, existing excursions, daily summaries, Saved Places,
     * and Wi-Fi overrides are left untouched so dev/user state stays intact.
     */
    fun seedDemoHistoryCalendar(
        anchorDate: LocalDate = LocalDate.now(),
        preserveExistingUserState: Boolean = false
    ): LocalDate {
        val metadataDb = callbacks.metadataDb
        val ringStore = callbacks.ringStore
        val homePlaceId: Int = if (preserveExistingUserState) {
            metadataDb.getKnownPlaces().firstOrNull()?.id ?: 0
        } else {
            for (exc in metadataDb.getExcursions()) {
                callbacks.detachActiveExcursionIfMatching(exc.id)
                metadataDb.deleteExcursion(exc.id)
            }
            metadataDb.deleteAllDailySummaries()

            val places = metadataDb.getKnownPlaces()
            val homePlace = places.firstOrNull { it.label == "Home" }
                ?: places.firstOrNull()
                ?: metadataDb.createKnownPlaceWithWifi("Home", "ChicagoHome-5G", "AA:BB:CC:11:22:33")
            callbacks.setFakeWifiSsidOverride("ChicagoHome-5G")
            callbacks.setManualKnownPlaceOverride(homePlace.id, refreshWifi = true)
            homePlace.id
        }
        val existingDates = if (preserveExistingUserState) {
            metadataDb.getDailySummariesInDateRange(
                deviceId = 1L,
                startDateIso = anchorDate.minusDays(55L).toString(),
                endDateIso = anchorDate.toString()
            ).keys
        } else {
            emptySet()
        }

        val zoneId = ZoneId.systemDefault()
        val nowSec = ((System.currentTimeMillis() / 1000L / 15L) * 15L)

        fun buildSummaryFromBins(
            date: LocalDate,
            pmBinsMinutes: IntArray,
            pmMax: Int,
            pmPeak8h: Float,
            co2BinsMinutes: IntArray,
            co2Max: Int,
            co2Peak8h: Int
        ): DailySummaryRecord {
            val pmSlots = IntArray(pmBinsMinutes.size) { pmBinsMinutes[it] * 4 }
            val co2Slots = IntArray(co2BinsMinutes.size) { co2BinsMinutes[it] * 4 }
            val totalSlots = pmSlots.sum().coerceAtLeast(1)
            val pmEdges = DailySummaryEngine.PM25_BIN_EDGES_V1
            val co2Edges = DailySummaryEngine.CO2_BIN_EDGES_V1
            var pmSum = 0.0
            var co2Sum = 0.0
            for (i in pmSlots.indices) {
                pmSum += pmSlots[i] * ((pmEdges[i] + pmEdges[i + 1]) * 0.5)
            }
            for (i in co2Slots.indices) {
                co2Sum += co2Slots[i] * ((co2Edges[i] + co2Edges[i + 1]) * 0.5)
            }
            fun percentile(edges: FloatArray, counts: IntArray, p: Double, cap: Float): Float {
                val target = totalSlots * p
                var acc = 0
                for (i in counts.indices) {
                    val c = counts[i]
                    if (c > 0 && acc + c >= target) {
                        val frac = ((target - acc) / c.toDouble()).toFloat().coerceIn(0f, 1f)
                        return minOf(cap, edges[i] + frac * (edges[i + 1] - edges[i]))
                    }
                    acc += c
                }
                return cap
            }
            val pmMean = (pmSum / totalSlots).toFloat()
            val co2Mean = (co2Sum / totalSlots).toFloat()
            return DailySummaryRecord(
                deviceId = 1L,
                localDate = date.toString(),
                recordedSec = totalSlots.toLong() * 15L,
                slotCount = totalSlots,
                histVersion = DailySummaryEngine.HIST_VERSION_V1,
                co2Mean = co2Mean,
                co2P50 = percentile(co2Edges, co2Slots, 0.5, co2Max.toFloat()).roundToInt(),
                co2P95 = percentile(co2Edges, co2Slots, 0.95, co2Max.toFloat()).roundToInt(),
                co2Max = co2Max,
                co2Peak8h = co2Peak8h,
                co2HistSlots = co2Slots,
                pm25Mean = pmMean,
                pm25P50 = percentile(pmEdges, pmSlots, 0.5, pmMax.toFloat()),
                pm25P95 = percentile(pmEdges, pmSlots, 0.95, pmMax.toFloat()),
                pm25Max = pmMax,
                pm25Peak8h = pmPeak8h,
                pm25HistSlots = pmSlots,
                pm10Mean = pmMean * 1.4f,
                pm10Max = (pmMax * 1.4f).roundToInt(),
                tempCMin = 19.8f,
                tempCMean = 21.6f,
                tempCMax = 23.4f,
                humidityMean = 43.0f
            )
        }

        // Seed past daily summaries (>14d including >1 month back and <=14d, skipping zero-data gap days & -2)
        val presetsByOffset = mapOf(
            // Late October - November (>1 month back for month picker & swipe testing; omit -44, -37, -29, -23)
            -48 to buildSummaryFromBins(anchorDate.minusDays(48), intArrayOf(610, 470, 210, 90, 0, 0, 0, 0, 0), 21, 9.2f, intArrayOf(490, 510, 290, 90, 0, 0, 0, 0, 0), 1180, 860),
            -47 to buildSummaryFromBins(anchorDate.minusDays(47), intArrayOf(280, 390, 340, 290, 90, 30, 0, 0, 0), 46, 21.4f, intArrayOf(360, 440, 340, 210, 70, 0, 0, 0, 0), 1460, 1040),
            -46 to buildSummaryFromBins(anchorDate.minusDays(46), intArrayOf(790, 460, 150, 40, 0, 0, 0, 0, 0), 18, 7.1f, intArrayOf(640, 520, 280, 0, 0, 0, 0, 0, 0), 930, 750),
            -45 to buildSummaryFromBins(anchorDate.minusDays(45), intArrayOf(110, 150, 100, 50, 0, 0, 0, 0, 0), 24, 10.6f, intArrayOf(130, 140, 90, 50, 0, 0, 0, 0, 0), 1120, 840),
            -43 to buildSummaryFromBins(anchorDate.minusDays(43), intArrayOf(660, 490, 210, 80, 0, 0, 0, 0, 0), 22, 8.9f, intArrayOf(510, 470, 310, 130, 20, 0, 0, 0, 0), 1240, 910),
            -42 to buildSummaryFromBins(anchorDate.minusDays(42), intArrayOf(520, 460, 270, 150, 40, 0, 0, 0, 0), 33, 14.2f, intArrayOf(420, 450, 330, 180, 60, 0, 0, 0, 0), 1390, 980),
            -41 to buildSummaryFromBins(anchorDate.minusDays(41), intArrayOf(840, 450, 120, 30, 0, 0, 0, 0, 0), 17, 6.4f, intArrayOf(710, 500, 230, 0, 0, 0, 0, 0, 0), 890, 720),
            -40 to buildSummaryFromBins(anchorDate.minusDays(40), intArrayOf(740, 500, 160, 40, 0, 0, 0, 0, 0), 19, 7.8f, intArrayOf(320, 390, 310, 240, 150, 30, 0, 0, 0), 1590, 1140),
            -39 to buildSummaryFromBins(anchorDate.minusDays(39), intArrayOf(590, 480, 240, 110, 20, 0, 0, 0, 0), 29, 12.1f, intArrayOf(460, 490, 310, 140, 40, 0, 0, 0, 0), 1320, 920),
            -38 to buildSummaryFromBins(anchorDate.minusDays(38), intArrayOf(810, 470, 130, 30, 0, 0, 0, 0, 0), 16, 6.8f, intArrayOf(650, 530, 260, 0, 0, 0, 0, 0, 0), 940, 770),
            -36 to buildSummaryFromBins(anchorDate.minusDays(36), intArrayOf(80, 160, 290, 520, 250, 100, 40, 0, 0), 74, 29.8f, intArrayOf(440, 490, 310, 160, 40, 0, 0, 0, 0), 1340, 930),
            -35 to buildSummaryFromBins(anchorDate.minusDays(35), intArrayOf(180, 310, 390, 420, 110, 30, 0, 0, 0), 48, 18.9f, intArrayOf(480, 520, 300, 120, 20, 0, 0, 0, 0), 1260, 880),
            -34 to buildSummaryFromBins(anchorDate.minusDays(34), intArrayOf(650, 500, 210, 80, 0, 0, 0, 0, 0), 23, 8.7f, intArrayOf(550, 510, 280, 100, 0, 0, 0, 0, 0), 1160, 830),
            -33 to buildSummaryFromBins(anchorDate.minusDays(33), intArrayOf(190, 210, 110, 40, 0, 0, 0, 0, 0), 21, 9.4f, intArrayOf(170, 200, 130, 50, 0, 0, 0, 0, 0), 1090, 820),
            -32 to buildSummaryFromBins(anchorDate.minusDays(32), intArrayOf(730, 510, 160, 40, 0, 0, 0, 0, 0), 18, 7.2f, intArrayOf(610, 520, 290, 20, 0, 0, 0, 0, 0), 1020, 790),
            -31 to buildSummaryFromBins(anchorDate.minusDays(31), intArrayOf(540, 480, 260, 130, 30, 0, 0, 0, 0), 34, 13.8f, intArrayOf(390, 430, 320, 210, 90, 0, 0, 0, 0), 1440, 1010),
            -30 to buildSummaryFromBins(anchorDate.minusDays(30), intArrayOf(690, 500, 190, 60, 0, 0, 0, 0, 0), 21, 8.3f, intArrayOf(220, 310, 310, 280, 220, 100, 0, 0, 0), 1780, 1340),
            -28 to buildSummaryFromBins(anchorDate.minusDays(28), intArrayOf(770, 490, 150, 30, 0, 0, 0, 0, 0), 17, 6.9f, intArrayOf(590, 540, 290, 20, 0, 0, 0, 0, 0), 1030, 780),
            -27 to buildSummaryFromBins(anchorDate.minusDays(27), intArrayOf(430, 450, 310, 190, 60, 0, 0, 0, 0), 36, 15.1f, intArrayOf(410, 460, 320, 180, 70, 0, 0, 0, 0), 1370, 950),
            -26 to buildSummaryFromBins(anchorDate.minusDays(26), intArrayOf(620, 510, 220, 90, 0, 0, 0, 0, 0), 24, 9.6f, intArrayOf(500, 510, 310, 120, 0, 0, 0, 0, 0), 1190, 850),
            -25 to buildSummaryFromBins(anchorDate.minusDays(25), intArrayOf(830, 470, 120, 20, 0, 0, 0, 0, 0), 15, 6.1f, intArrayOf(690, 510, 240, 0, 0, 0, 0, 0, 0), 910, 730),
            -24 to buildSummaryFromBins(anchorDate.minusDays(24), intArrayOf(60, 90, 80, 40, 0, 0, 0, 0, 0), 22, 10.1f, intArrayOf(70, 90, 70, 40, 0, 0, 0, 0, 0), 1140, 870),
            -22 to buildSummaryFromBins(anchorDate.minusDays(22), intArrayOf(510, 470, 260, 150, 50, 0, 0, 0, 0), 32, 13.7f, intArrayOf(430, 460, 320, 170, 60, 0, 0, 0, 0), 1350, 960),
            -21 to buildSummaryFromBins(anchorDate.minusDays(21), intArrayOf(750, 490, 160, 40, 0, 0, 0, 0, 0), 19, 7.6f, intArrayOf(560, 510, 310, 60, 0, 0, 0, 0, 0), 1110, 810),
            -20 to buildSummaryFromBins(anchorDate.minusDays(20), intArrayOf(240, 340, 380, 340, 110, 30, 0, 0, 0), 49, 20.5f, intArrayOf(380, 430, 340, 200, 90, 0, 0, 0, 0), 1490, 1080),
            // Recent 19 days (skipping -15 & -5 as zero-data days; -2 matched to ring showcase day)
            -19 to buildSummaryFromBins(anchorDate.minusDays(19), intArrayOf(580, 460, 160, 60, 0, 0, 0, 0, 0), 22, 8.6f, intArrayOf(520, 480, 210, 50, 0, 0, 0, 0, 0), 1120, 810),
            -18 to buildSummaryFromBins(anchorDate.minusDays(18), intArrayOf(720, 510, 170, 40, 0, 0, 0, 0, 0), 18, 7.4f, intArrayOf(640, 520, 280, 0, 0, 0, 0, 0, 0), 920, 760),
            -17 to buildSummaryFromBins(anchorDate.minusDays(17), intArrayOf(480, 420, 180, 90, 0, 0, 0, 0, 0), 23, 10.2f, intArrayOf(420, 490, 200, 60, 0, 0, 0, 0, 0), 1140, 840),
            -16 to buildSummaryFromBins(anchorDate.minusDays(16), intArrayOf(310, 420, 310, 270, 55, 15, 0, 0, 0), 41, 16.8f, intArrayOf(340, 420, 310, 190, 90, 30, 0, 0, 0), 1680, 1120),
            -14 to buildSummaryFromBins(anchorDate.minusDays(14), intArrayOf(410, 330, 110, 50, 0, 0, 0, 0, 0), 19, 7.9f, intArrayOf(390, 340, 140, 30, 0, 0, 0, 0, 0), 1080, 760),
            -13 to buildSummaryFromBins(anchorDate.minusDays(13), intArrayOf(820, 490, 110, 20, 0, 0, 0, 0, 0), 16, 6.2f, intArrayOf(680, 510, 250, 0, 0, 0, 0, 0, 0), 910, 740),
            -12 to buildSummaryFromBins(anchorDate.minusDays(12), intArrayOf(740, 510, 150, 40, 0, 0, 0, 0, 0), 17, 6.9f, intArrayOf(440, 460, 290, 170, 80, 0, 0, 0, 0), 1410, 1050),
            -11 to buildSummaryFromBins(anchorDate.minusDays(11), intArrayOf(360, 410, 320, 230, 30, 0, 0, 0, 0), 31, 13.4f, intArrayOf(360, 450, 320, 150, 70, 0, 0, 0, 0), 1380, 960),
            -10 to buildSummaryFromBins(anchorDate.minusDays(10), intArrayOf(60, 140, 240, 570, 260, 130, 40, 0, 0), 68, 31.2f, intArrayOf(490, 540, 280, 110, 20, 0, 0, 0, 0), 1290, 880),
            -9 to buildSummaryFromBins(anchorDate.minusDays(9), intArrayOf(120, 280, 420, 490, 100, 30, 0, 0, 0), 44, 19.6f, intArrayOf(520, 560, 260, 90, 10, 0, 0, 0, 0), 1230, 840),
            -8 to buildSummaryFromBins(anchorDate.minusDays(8), intArrayOf(590, 450, 160, 30, 0, 0, 0, 0, 0), 17, 7.1f, intArrayOf(480, 440, 310, 0, 0, 0, 0, 0, 0), 950, 780),
            -7 to buildSummaryFromBins(anchorDate.minusDays(7), intArrayOf(860, 460, 100, 20, 0, 0, 0, 0, 0), 16, 5.8f, intArrayOf(280, 340, 280, 240, 210, 90, 0, 0, 0), 1720, 1280),
            -6 to buildSummaryFromBins(anchorDate.minusDays(6), intArrayOf(120, 140, 70, 30, 0, 0, 0, 0, 0), 24, 8.3f, intArrayOf(90, 120, 80, 50, 20, 0, 0, 0, 0), 1360, 910),
            -4 to buildSummaryFromBins(anchorDate.minusDays(4), intArrayOf(20, 45, 45, 40, 0, 0, 0, 0, 0), 23, 11.4f, intArrayOf(15, 30, 45, 40, 20, 0, 0, 0, 0), 1410, 1020),
            -3 to buildSummaryFromBins(anchorDate.minusDays(3), intArrayOf(710, 510, 180, 40, 0, 0, 0, 0, 0), 18, 7.5f, intArrayOf(610, 540, 290, 0, 0, 0, 0, 0, 0), 960, 760),
            -2 to buildSummaryFromBins(anchorDate.minusDays(2), intArrayOf(620, 460, 180, 80, 15, 12, 10, 3, 0), 112, 12.4f, intArrayOf(480, 490, 260, 110, 40, 0, 0, 0, 0), 1380, 890),
            -1 to buildSummaryFromBins(anchorDate.minusDays(1), intArrayOf(640, 520, 210, 70, 0, 0, 0, 0, 0), 22, 8.8f, intArrayOf(310, 440, 350, 210, 110, 20, 0, 0, 0), 1640, 1160)
        )
        for (rec in presetsByOffset.values) {
            if (rec.localDate !in existingDates) {
                metadataDb.upsertDailySummary(rec)
            }
        }

        // Pinned trip >14 days ago so summary-only days still link pinned excursions
        if (!preserveExistingUserState || metadataDb.getExcursions().none { it.title == "Clinic Visit & Bus" }) {
            val pinnedDate = anchorDate.minusDays(16)
            val pinnedStart = DailySummaryEngine.localDayEpochBounds(pinnedDate, zoneId).first + 9L * 3600L
            val pinnedEnd = pinnedStart + 6300L // 1h 45m
            val pinnedSlots = ArrayList<AqlRingBufferStore.RingSlotRecord>(420)
            var pt = pinnedStart
            while (pt <= pinnedEnd) {
                pinnedSlots.add(
                    AqlRingBufferStore.RingSlotRecord(
                        bucketEpochSec = pt,
                        sampleCount = 1,
                        knownPlaceId = 0,
                        co2PpmMean = 920,
                        co2PpmMin = 900,
                        co2PpmMax = 940,
                        pm25MeanX10 = 160,
                        pm25Max = 18,
                        pm10MeanX10 = 210,
                        pm10Max = 23,
                        tempCMeanX10 = 210,
                        humidityMeanX10 = 440,
                        batteryPctLast = 84,
                        rssiDbmLast = -58,
                        speedMpsX100 = 140,
                        gpsAccuracyMX10 = 120
                    )
                )
                pt += 15L
            }
            metadataDb.createImportedExcursion(
                deviceId = 1L,
                startEpochSec = pinnedStart,
                endEpochSec = pinnedEnd,
                title = "Clinic Visit & Bus",
                notes = "",
                isPinned = true,
                slices = listOf(
                    ImportedSliceSpec(pinnedStart, pinnedStart + 1800L, "Bus", ""),
                    ImportedSliceSpec(pinnedStart + 1800L, pinnedEnd, "Indoor Visit", "")
                ),
                pinnedSlots = pinnedSlots
            )
        }

        // Write lightweight chronological .aqlring samples across the 14-day window so
        // 14d top-bar indicators, Today live summary, and Inspect Day in Trips work rapidly.
        val showcaseDate = anchorDate.minusDays(2L)
        for (offset in -13..0) {
            val d = anchorDate.plusDays(offset.toLong())
            if (offset == -5) continue // zero-data day inside 14d window
            val (dStart, dEnd) = DailySummaryEngine.localDayEpochBounds(d, zoneId)
            if (offset == -2) {
                // 30-min baseline ticks + 15s dense spike during 18:00..18:45
                val spikeStart = dStart + 18L * 3600L
                val spikeEnd = dStart + 18L * 3600L + 2700L
                var ts = dStart
                while (ts <= dStart + 23L * 3600L - 15L) {
                    val pm25 = when {
                        ts in (spikeStart + 720L)..(spikeStart + 900L) -> 112
                        ts in (spikeStart + 450L) until (spikeStart + 720L) -> 68
                        ts in (spikeStart + 900L)..(spikeStart + 1500L) -> 42
                        ts in spikeStart..spikeEnd -> 26
                        else -> 6
                    }
                    val co2 = if (ts in spikeStart..spikeEnd) 1260 else 720
                    ringStore.writeSample(
                        AqlRingBufferStore.RawSampleInput(
                            timestampEpochSec = ts,
                            knownPlaceId = homePlaceId,
                            co2Ppm = co2,
                            pm25Ugm3 = pm25,
                            pm10Ugm3 = (pm25 * 1.3f).roundToInt(),
                            tempC = 21.8f,
                            humidityPct = 42.5f,
                            batteryPct = 92,
                            rssiDbm = -55
                        )
                    )
                    ts += if (ts in spikeStart until spikeEnd) 15L else 1800L
                }
            } else if (offset == 0) {
                val endCap = minOf(dEnd, nowSec)
                val step = 60L
                var ts = maxOf(dStart, endCap - 16L * 3600L)
                var idx = 0
                while (ts <= endCap) {
                    val pm25 = if (idx % 17 == 0) 14 else 6 + (idx % 5)
                    val co2 = 680 + ((idx % 14) * 24)
                    ringStore.writeSample(
                        AqlRingBufferStore.RawSampleInput(
                            timestampEpochSec = ts,
                            knownPlaceId = homePlaceId,
                            co2Ppm = co2,
                            pm25Ugm3 = pm25,
                            pm10Ugm3 = pm25 + 4,
                            tempC = 21.5f,
                            humidityPct = 44.0f,
                            batteryPct = 88,
                            rssiDbm = -54
                        )
                    )
                    ts += step
                    idx++
                }
            } else {
                val step = 3600L
                val spanEnd = if (offset == -4) dStart + 9000L else if (offset == -6) dStart + 21600L else dEnd
                var ts = dStart
                while (ts <= spanEnd) {
                    ringStore.writeSample(
                        AqlRingBufferStore.RawSampleInput(
                            timestampEpochSec = ts,
                            knownPlaceId = homePlaceId,
                            co2Ppm = 720,
                            pm25Ugm3 = 8,
                            pm10Ugm3 = 11,
                            tempC = 21.4f,
                            humidityPct = 43.0f,
                            batteryPct = 90,
                            rssiDbm = -56
                        )
                    )
                    ts += step
                }
            }
        }
        ringStore.flush()
        callbacks.reseedRollingTrackerFromRing(nowSec)
        callbacks.updateOngoingForegroundNotification(true)
        return showcaseDate
    }

    companion object {
        fun buildSyntheticCgdn1Frame(
            co2Ppm: Int,
            pm25Ugm3: Int,
            pm10Ugm3: Int,
            tempX10: Int,
            humX10: Int,
            batteryPct: Int,
            rssiDbm: Int,
            timestampMs: Long = System.currentTimeMillis()
        ): QingpingBleParser.DecodedQingpingFrame? {
            val payload = ByteBuffer.allocate(27).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(0x08.toByte())
                put(0x0E.toByte()) // CGDN1 Air Monitor Lite
                put(byteArrayOf(0xCD.toByte(), 0xAB.toByte(), 0x12, 0x34, 0x2D, 0x58))
                put(0x01.toByte()); put(0x04.toByte()); putShort(tempX10.toShort()); putShort(humX10.toShort())
                put(0x12.toByte()); put(0x04.toByte()); putShort(pm25Ugm3.toShort()); putShort(pm10Ugm3.toShort())
                put(0x13.toByte()); put(0x02.toByte()); putShort(co2Ppm.toShort())
                put(0x02.toByte()); put(0x01.toByte()); put(batteryPct.toByte())
            }.array()

            return QingpingBleParser.parseServiceData(
                payload,
                timestampMs = timestampMs,
                rssiDbm = rssiDbm
            )
        }
    }
}
