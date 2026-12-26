package io.github.androidaql.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

enum class BleCollectionMode(val displayName: String, val description: String) {
    PERIODIC_GATT_KEEPALIVE(
        "Automatic Offline Setup & Keep-Awake (Default)",
        "Passive 0xFDCD / BTHome v2 scanning, plus automatic one-time offline setup (0x88) and brief GATT time-sync keep-alive when needed."
    ),
    PASSIVE_ONLY(
        "Passive Broadcasts Only (External Hub)",
        "Never connects GATT. Use when running BTHome v2 custom firmware or when another hub already keeps the CGDN1 awake."
    )
}

data class MonitorDevice(
    val id: Long,
    val macAddress: String,
    val modelCode: String,
    val nickname: String,
    val isActivePortable: Boolean
)

data class KnownPlace(
    val id: Int,
    val label: String,
    val networks: List<KnownWifiNetwork> = emptyList()
)

data class KnownWifiNetwork(
    val id: Long,
    val knownPlaceId: Int,
    val ssid: String,
    val bssidListCsv: String
)

data class SegmentPreset(
    val id: Long,
    val label: String,
    val iconEmoji: String,
    val sortOrder: Int
)

data class ExcursionRecord(
    val id: Long,
    val deviceId: Long,
    val startEpochSec: Long,
    val endEpochSec: Long?,
    val isPinned: Boolean,
    val title: String,
    val notes: String,
    val isManual: Boolean = false
)

data class SessionSliceRecord(
    val id: Long,
    val excursionId: Long,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val includeInExport: Boolean,
    val label: String,
    val notes: String
)

data class TimelineNoteRecord(
    val id: Long,
    val timestampEpochSec: Long,
    val text: String,
    val createdEpochSec: Long
)

data class ImportedSliceSpec(
    val startEpochSec: Long,
    val endEpochSec: Long,
    val label: String,
    val notes: String,
    val includeInExport: Boolean = true
)

enum class TrimExcursionResult {
    TRIMMED,
    OUTSIDE_BOUNDS,
    UNREADABLE_PINNED_DATA,
    STORAGE_ERROR
}

/**
 * Relational metadata store using Android's SQLiteOpenHelper strictly for low-volume
 * metadata: devices, multi-network Saved Places, customizable Segment Presets, Excursions,
 * shared-divider Session Slices, and Pinned Slice binary blobs.
 */
class MetadataDatabase(context: Context, dbName: String = DB_NAME) :
    SQLiteOpenHelper(context, dbName, null, DB_VERSION) {

    class UnsupportedNewerDatabaseVersionException(
        val onDiskVersion: Int,
        val supportedVersion: Int
    ) : SQLiteException("Can't downgrade database from version $onDiskVersion to $supportedVersion")

    private val cacheLock = Any()
    private var knownPlacesCache: List<KnownPlace>? = null
    private val deviceByMacCache = HashMap<String, MonitorDevice>()
    @Volatile
    private var legacyAqlpCompactionChecked: Boolean = false
    @Volatile
    private var legacyCompactionCancelled: Boolean = false
    private val legacyCompactionRunning = AtomicBoolean(false)
    @Volatile
    private var legacyCompactionThread: Thread? = null
    private val skippedLegacyExcursionIds = Collections.synchronizedSet(HashSet<Long>())
    internal var onPinnedReadRowHookForTesting: ((Int) -> Unit)? = null

    private data class PinnedRowFingerprint(
        val id: Long,
        val startEpochSec: Long,
        val endEpochSec: Long,
        val payloadBytes: Int
    )

    private data class PinnedHeaderSummary(
        val rowCount: Int,
        val minStartEpochSec: Long,
        val maxEndEpochSec: Long,
        val totalSlotCount: Int,
        val hasUnreadableRow: Boolean
    )

    override fun close() {
        legacyCompactionCancelled = true
        val worker = legacyCompactionThread
        if (worker != null && worker !== Thread.currentThread()) {
            runCatching { worker.join(1_500L) }
        }
        synchronized(cacheLock) {
            knownPlacesCache = null
            deviceByMacCache.clear()
        }
        legacyAqlpCompactionChecked = false
        skippedLegacyExcursionIds.clear()
        super.close()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE monitor_device (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                mac_address TEXT NOT NULL UNIQUE,
                model_code TEXT NOT NULL,
                nickname TEXT NOT NULL,
                is_active_portable INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE known_place (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                label TEXT NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE known_wifi_network (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                known_place_id INTEGER NOT NULL,
                ssid TEXT NOT NULL,
                bssid_list TEXT NOT NULL DEFAULT '',
                FOREIGN KEY(known_place_id) REFERENCES known_place(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE segment_preset (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                label TEXT NOT NULL,
                icon_emoji TEXT NOT NULL,
                sort_order INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE excursion (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                device_id INTEGER NOT NULL,
                start_epoch_sec INTEGER NOT NULL,
                end_epoch_sec INTEGER,
                is_pinned INTEGER NOT NULL DEFAULT 0,
                title TEXT NOT NULL,
                notes TEXT NOT NULL DEFAULT '',
                is_manual INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE session_slice (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                excursion_id INTEGER NOT NULL,
                start_epoch_sec INTEGER NOT NULL,
                end_epoch_sec INTEGER NOT NULL,
                include_in_export INTEGER NOT NULL DEFAULT 1,
                label TEXT NOT NULL,
                notes TEXT NOT NULL DEFAULT '',
                FOREIGN KEY(excursion_id) REFERENCES excursion(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE pinned_slice_data (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                excursion_id INTEGER NOT NULL,
                slice_id INTEGER,
                start_epoch_sec INTEGER NOT NULL,
                end_epoch_sec INTEGER NOT NULL,
                raw_samples_payload BLOB NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE timeline_note (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp_epoch_sec INTEGER NOT NULL,
                text TEXT NOT NULL,
                created_epoch_sec INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_timeline_note_ts ON timeline_note(timestamp_epoch_sec)"
        )

        createDailySummaryTable(db)

        seedDefaultSegmentPresets(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE excursion ADD COLUMN is_manual INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 3) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS timeline_note (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    timestamp_epoch_sec INTEGER NOT NULL,
                    text TEXT NOT NULL,
                    created_epoch_sec INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_timeline_note_ts ON timeline_note(timestamp_epoch_sec)"
            )
        }
        if (oldVersion < 4) {
            createDailySummaryTable(db)
        }
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        throw UnsupportedNewerDatabaseVersionException(
            onDiskVersion = oldVersion,
            supportedVersion = newVersion
        )
    }

    private fun createDailySummaryTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS daily_summary (
                device_id INTEGER NOT NULL,
                local_date TEXT NOT NULL,
                recorded_sec INTEGER NOT NULL,
                slot_count INTEGER NOT NULL,
                hist_version INTEGER NOT NULL DEFAULT 1,
                co2_mean REAL NOT NULL,
                co2_p50 INTEGER NOT NULL,
                co2_p95 INTEGER NOT NULL,
                co2_max INTEGER NOT NULL,
                co2_peak_8h INTEGER NOT NULL,
                pm25_mean REAL NOT NULL,
                pm25_p50 REAL NOT NULL,
                pm25_p95 REAL NOT NULL,
                pm25_max INTEGER NOT NULL,
                pm25_peak_8h REAL NOT NULL,
                pm10_mean REAL NOT NULL,
                pm10_max INTEGER NOT NULL,
                temp_c_min REAL NOT NULL,
                temp_c_mean REAL NOT NULL,
                temp_c_max REAL NOT NULL,
                humidity_mean REAL NOT NULL,
                co2_hist_blob BLOB NOT NULL,
                pm25_hist_blob BLOB NOT NULL,
                PRIMARY KEY (device_id, local_date)
            )
            """.trimIndent()
        )
    }

    private fun seedDefaultSegmentPresets(db: SQLiteDatabase) {
        val defaults = listOf(
            "Bus" to "🚌",
            "Train / L" to "🚇",
            "Cab / Car" to "🚕",
            "Coffee Shop" to "☕",
            "Restaurant" to "🍽️",
            "Indoor Visit" to "🏢",
            "Outdoor Walk" to "🚶"
        )
        for ((idx, item) in defaults.withIndex()) {
            val cv = ContentValues().apply {
                put("label", item.first)
                put("icon_emoji", item.second)
                put("sort_order", idx)
            }
            db.insert("segment_preset", null, cv)
        }
    }

    fun upsertMonitorDevice(macAddress: String, modelCode: String, nickname: String): MonitorDevice {
        synchronized(cacheLock) { deviceByMacCache[macAddress] }?.let { return it }
        val db = writableDatabase
        db.rawQuery(
            "SELECT id, mac_address, model_code, nickname, is_active_portable FROM monitor_device WHERE mac_address = ?",
            arrayOf(macAddress)
        ).use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                val existing = MonitorDevice(id, c.getString(1), c.getString(2), c.getString(3), c.getInt(4) != 0)
                synchronized(cacheLock) {
                    deviceByMacCache[macAddress] = existing
                }
                return existing
            }
        }
        val cv = ContentValues().apply {
            put("mac_address", macAddress)
            put("model_code", modelCode)
            put("nickname", nickname)
            put("is_active_portable", 1)
        }
        val id = db.insert("monitor_device", null, cv)
        val created = MonitorDevice(id, macAddress, modelCode, nickname, true)
        synchronized(cacheLock) {
            deviceByMacCache[macAddress] = created
        }
        return created
    }

    fun getPrimaryDevice(): MonitorDevice? {
        readableDatabase.rawQuery(
            "SELECT id, mac_address, model_code, nickname, is_active_portable FROM monitor_device ORDER BY id ASC LIMIT 1",
            null
        ).use { c ->
            if (c.moveToFirst()) {
                return MonitorDevice(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getInt(4) != 0)
            }
        }
        return null
    }

    fun getDeviceById(deviceId: Long): MonitorDevice? {
        readableDatabase.rawQuery(
            "SELECT id, mac_address, model_code, nickname, is_active_portable FROM monitor_device WHERE id = ?",
            arrayOf(deviceId.toString())
        ).use { c ->
            if (c.moveToFirst()) {
                return MonitorDevice(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getInt(4) != 0)
            }
        }
        return null
    }

    /**
     * Creates a new Saved Place or links an additional Wi-Fi SSID/BSSID to an existing Saved Place.
     */
    fun createKnownPlaceWithWifi(placeLabel: String, ssid: String, bssid: String? = null): KnownPlace {
        val db = writableDatabase
        val placeCv = ContentValues().apply { put("label", placeLabel) }
        val placeId = db.insert("known_place", null, placeCv).toInt()
        synchronized(cacheLock) {
            knownPlacesCache = null
        }
        linkWifiToKnownPlace(placeId, ssid, bssid)
        return getKnownPlaces().first { it.id == placeId }
    }

    fun linkWifiToKnownPlace(knownPlaceId: Int, ssid: String, bssid: String? = null) {
        val cleanSsid = ssid.trim().removeSurrounding("\"")
        if (cleanSsid.isEmpty()) return
        val normalizedBssid = bssid?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        val db = writableDatabase
        db.rawQuery(
            "SELECT id, bssid_list FROM known_wifi_network WHERE known_place_id = ? AND ssid = ?",
            arrayOf(knownPlaceId.toString(), cleanSsid)
        ).use { c ->
            if (c.moveToFirst()) {
                val netId = c.getLong(0)
                val existingBssids = c.getString(1)
                    .split(",")
                    .map { it.trim().uppercase() }
                    .filter { it.isNotEmpty() }
                    .toMutableSet()
                if (normalizedBssid != null && existingBssids.add(normalizedBssid)) {
                    val cv = ContentValues().apply { put("bssid_list", existingBssids.joinToString(",")) }
                    db.update("known_wifi_network", cv, "id = ?", arrayOf(netId.toString()))
                    synchronized(cacheLock) {
                        knownPlacesCache = null
                    }
                }
                return
            }
        }
        val cv = ContentValues().apply {
            put("known_place_id", knownPlaceId)
            put("ssid", cleanSsid)
            put("bssid_list", normalizedBssid ?: "")
        }
        db.insert("known_wifi_network", null, cv)
        synchronized(cacheLock) {
            knownPlacesCache = null
        }
    }

    fun getKnownPlaces(): List<KnownPlace> {
        synchronized(cacheLock) { knownPlacesCache }?.let { return it }
        val db = readableDatabase
        val networksByPlace = mutableMapOf<Int, MutableList<KnownWifiNetwork>>()
        db.rawQuery("SELECT id, known_place_id, ssid, bssid_list FROM known_wifi_network", null).use { c ->
            while (c.moveToNext()) {
                val placeId = c.getInt(1)
                networksByPlace.getOrPut(placeId) { mutableListOf() }.add(
                    KnownWifiNetwork(c.getLong(0), placeId, c.getString(2), c.getString(3))
                )
            }
        }
        val places = mutableListOf<KnownPlace>()
        db.rawQuery("SELECT id, label FROM known_place ORDER BY id ASC", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getInt(0)
                places.add(KnownPlace(id, c.getString(1), networksByPlace[id]?.toList() ?: emptyList()))
            }
        }
        val result = places.toList()
        synchronized(cacheLock) {
            knownPlacesCache = result
        }
        return result
    }

    fun matchKnownPlaceByWifi(
        ssid: String?,
        bssid: String?,
        knownPlaces: List<KnownPlace> = getKnownPlaces()
    ): KnownPlace? {
        val cleanSsid = ssid?.trim()?.removeSurrounding("\"") ?: ""
        val cleanBssid = bssid?.trim()?.uppercase() ?: ""
        if (cleanSsid.isEmpty() && cleanBssid.isEmpty()) return null

        for (place in knownPlaces) {
            for (net in place.networks) {
                val bssids = net.bssidListCsv.split(",").map { it.trim().uppercase() }.filter { it.isNotEmpty() }
                if (cleanBssid.isNotEmpty() && cleanBssid in bssids) {
                    return place
                }
                if (cleanSsid.isNotEmpty() && net.ssid.equals(cleanSsid, ignoreCase = true)) {
                    // Passively learn new mesh BSSID if seen on matching SSID
                    if (cleanBssid.isNotEmpty() && cleanBssid != "02:00:00:00:00:00") {
                        linkWifiToKnownPlace(place.id, cleanSsid, cleanBssid)
                    }
                    return place
                }
            }
        }
        return null
    }

    fun getSegmentPresets(): List<SegmentPreset> {
        val out = mutableListOf<SegmentPreset>()
        readableDatabase.rawQuery(
            "SELECT id, label, icon_emoji, sort_order FROM segment_preset ORDER BY sort_order ASC, id ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(SegmentPreset(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3)))
            }
        }
        return out
    }

    fun addSegmentPreset(label: String, iconEmoji: String): SegmentPreset {
        val db = writableDatabase
        val nextOrder = getSegmentPresets().size
        val cv = ContentValues().apply {
            put("label", label.trim())
            put("icon_emoji", iconEmoji.ifBlank { "🏷️" })
            put("sort_order", nextOrder)
        }
        val id = db.insert("segment_preset", null, cv)
        return SegmentPreset(id, label.trim(), iconEmoji.ifBlank { "🏷️" }, nextOrder)
    }

    fun startExcursion(
        deviceId: Long,
        startEpochSec: Long,
        title: String,
        isManual: Boolean = false
    ): ExcursionRecord {
        val db = writableDatabase
        // Coalesce hallway/elevator Wi-Fi edge flicker: if the most recent excursion for this device
        // ended within <= MICRO_EXCURSION_COALESCE_GAP_SEC of startEpochSec (or is still open),
        // resume it instead of creating a fragmented micro-excursion.
        db.rawQuery(
            """
            SELECT id, start_epoch_sec, end_epoch_sec, is_pinned, title, notes, is_manual
            FROM excursion
            WHERE device_id = ?
            ORDER BY start_epoch_sec DESC, id DESC
            LIMIT 1
            """.trimIndent(),
            arrayOf(deviceId.toString())
        ).use { c ->
            if (c.moveToFirst()) {
                val prevId = c.getLong(0)
                val prevStart = c.getLong(1)
                val prevEnd = if (c.isNull(2)) null else c.getLong(2)
                val prevPinned = c.getInt(3) != 0
                val prevTitle = c.getString(4)
                val prevNotes = c.getString(5)
                val prevManual = c.getInt(6) != 0
                val prevSlices = getSlicesForExcursion(prevId)
                val isUntouchedDefault = prevSlices.size == 1 &&
                    prevSlices[0].label == DEFAULT_SLICE_LABEL &&
                    prevSlices[0].notes.isBlank() &&
                    prevSlices[0].startEpochSec == prevStart
                val canCoalesceClosedAuto = !isManual &&
                    prevEnd != null &&
                    isUntouchedDefault &&
                    startEpochSec >= prevStart &&
                    (startEpochSec - prevEnd) <= MICRO_EXCURSION_COALESCE_GAP_SEC
                if (prevEnd == null || canCoalesceClosedAuto) {
                    val updatedManual = prevManual || isManual
                    val reopenCv = ContentValues().apply {
                        putNull("end_epoch_sec")
                        if (updatedManual && !prevManual) {
                            put("is_manual", 1)
                        }
                    }
                    db.update("excursion", reopenCv, "id = ?", arrayOf(prevId.toString()))
                    updateOngoingExcursionEnd(prevId, maxOf(startEpochSec, prevEnd ?: startEpochSec), closeExcursion = false)
                    return ExcursionRecord(prevId, deviceId, prevStart, null, prevPinned, prevTitle, prevNotes, updatedManual)
                }
            }
        }

        val cv = ContentValues().apply {
            put("device_id", deviceId)
            put("start_epoch_sec", startEpochSec)
            putNull("end_epoch_sec")
            put("is_pinned", 0)
            put("title", title)
            put("notes", "")
            put("is_manual", if (isManual) 1 else 0)
        }
        val excursionId = db.insert("excursion", null, cv)
        // v1 Manual Slicing: Start with a single contiguous slice spanning the excursion
        val sliceCv = ContentValues().apply {
            put("excursion_id", excursionId)
            put("start_epoch_sec", startEpochSec)
            put("end_epoch_sec", startEpochSec + 15)
            put("include_in_export", 1)
            put("label", DEFAULT_SLICE_LABEL)
            put("notes", "")
        }
        db.insert("session_slice", null, sliceCv)
        return ExcursionRecord(excursionId, deviceId, startEpochSec, null, false, title, "", isManual)
    }

    fun markExcursionManual(excursionId: Long) {
        val cv = ContentValues().apply { put("is_manual", 1) }
        writableDatabase.update("excursion", cv, "id = ?", arrayOf(excursionId.toString()))
    }

    /**
     * Coalesces fragmented micro-excursions separated by `<= 90s` of fringe Wi-Fi (such as in
     * an elevator shaft or hallway), automatically removes standalone closed, unpinned, untouched
     * auto-created Wi-Fi blips shorter than `180s` (3m) once the 90s coalesce grace window has
     * elapsed (never deleting manually started, pinned, renamed, or edited trips), and ensures
     * `knownPlaceId = 0` in [ringStore] across confirmed/kept excursion windows.
     */
    fun coalesceMicroExcursionsAndRestoreRingPlaceIds(
        ringStore: AqlRingBufferStore,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ) {
        val db = writableDatabase
        val chronological = getExcursions().sortedWith(compareBy<ExcursionRecord> { it.startEpochSec }.thenBy { it.id })
        if (chronological.isEmpty()) return

        var current = chronological.first()
        for (i in 1 until chronological.size) {
            val next = chronological[i]
            val currEnd = current.endEpochSec ?: next.startEpochSec
            val gapSec = next.startEpochSec - currEnd
            val nextSlices = getSlicesForExcursion(next.id)
            val nextHasCustomSlices = nextSlices.size > 1 || nextSlices.any { it.label != DEFAULT_SLICE_LABEL || it.notes.isNotBlank() }

            if (current.deviceId == next.deviceId && gapSec < 0L) {
                val nextEnd = next.endEpochSec ?: Long.MAX_VALUE
                if (next.startEpochSec >= current.startEpochSec && nextEnd <= currEnd && !nextHasCustomSlices) {
                    val mergedPinned = current.isPinned || next.isPinned
                    val mergedManual = current.isManual || next.isManual
                    val mergedOk = try {
                        db.beginTransaction()
                        try {
                            val currCv = ContentValues().apply {
                                if (mergedPinned && !current.isPinned) put("is_pinned", 1)
                                if (mergedManual && !current.isManual) put("is_manual", 1)
                            }
                            if (currCv.size() > 0) {
                                db.update("excursion", currCv, "id = ?", arrayOf(current.id.toString()))
                            }
                            val reparentPinCv = ContentValues().apply { put("excursion_id", current.id) }
                            db.update("pinned_slice_data", reparentPinCv, "excursion_id = ?", arrayOf(next.id.toString()))
                            db.delete("session_slice", "excursion_id = ?", arrayOf(next.id.toString()))
                            db.delete("excursion", "id = ?", arrayOf(next.id.toString()))
                            db.setTransactionSuccessful()
                            true
                        } finally {
                            db.endTransaction()
                        }
                    } catch (e: SQLiteException) {
                        Log.w(TAG, "Coalesce contained merge failed for excursions ${current.id} and ${next.id}", e)
                        false
                    }
                    if (!mergedOk) {
                        current = next
                        continue
                    }
                    if (mergedPinned) {
                        runCatching { setExcursionPinned(current.id, true, ringStore) }
                            .onFailure { e -> Log.w(TAG, "Coalesce re-pin failed for excursion ${current.id}", e) }
                    }
                    current = current.copy(isPinned = mergedPinned, isManual = mergedManual)
                } else {
                    current = if (nextEnd > currEnd) next else current
                }
            } else if (current.deviceId == next.deviceId && gapSec in 0L..MICRO_EXCURSION_COALESCE_GAP_SEC) {
                val mergedEnd = if (next.endEpochSec == null) null else maxOf(currEnd, next.endEpochSec)
                val mergedPinned = current.isPinned || next.isPinned
                val mergedManual = current.isManual || next.isManual
                // Prefer the title of whichever excursion was longer
                val currDur = (current.endEpochSec ?: current.startEpochSec) - current.startEpochSec
                val nextDur = (next.endEpochSec ?: next.startEpochSec) - next.startEpochSec
                val mergedTitle = if (nextDur > currDur) next.title else current.title
                val mergedNotes = listOf(current.notes, next.notes).filter { it.isNotBlank() }.joinToString("\n")

                val mergedOk = try {
                    db.beginTransaction()
                    try {
                        val cv = ContentValues().apply {
                            if (mergedEnd == null) putNull("end_epoch_sec") else put("end_epoch_sec", mergedEnd)
                            put("is_pinned", if (mergedPinned) 1 else 0)
                            put("is_manual", if (mergedManual) 1 else 0)
                            put("title", mergedTitle)
                            put("notes", mergedNotes)
                        }
                        db.update("excursion", cv, "id = ?", arrayOf(current.id.toString()))

                        // If next had custom slices (> 1 slice or labeled), re-parent them; otherwise extend current's last slice
                        if (nextHasCustomSlices) {
                            val currSlices = getSlicesForExcursion(current.id)
                            val lastCurrSlice = currSlices.lastOrNull()
                            if (lastCurrSlice != null && nextSlices.first().startEpochSec > lastCurrSlice.startEpochSec) {
                                val extCv = ContentValues().apply { put("end_epoch_sec", nextSlices.first().startEpochSec) }
                                db.update("session_slice", extCv, "id = ?", arrayOf(lastCurrSlice.id.toString()))
                            }
                            val reparentCv = ContentValues().apply { put("excursion_id", current.id) }
                            db.update("session_slice", reparentCv, "excursion_id = ?", arrayOf(next.id.toString()))
                        } else {
                            updateOngoingExcursionEnd(current.id, mergedEnd ?: next.startEpochSec, closeExcursion = false)
                        }
                        val reparentPinCv = ContentValues().apply { put("excursion_id", current.id) }
                        db.update("pinned_slice_data", reparentPinCv, "excursion_id = ?", arrayOf(next.id.toString()))
                        db.delete("session_slice", "excursion_id = ?", arrayOf(next.id.toString()))
                        db.delete("excursion", "id = ?", arrayOf(next.id.toString()))
                        db.setTransactionSuccessful()
                        true
                    } finally {
                        db.endTransaction()
                    }
                } catch (e: SQLiteException) {
                    Log.w(TAG, "Coalesce adjacent merge failed for excursions ${current.id} and ${next.id}", e)
                    false
                }
                if (!mergedOk) {
                    current = next
                    continue
                }
                current = current.copy(
                    endEpochSec = mergedEnd,
                    isPinned = mergedPinned,
                    isManual = mergedManual,
                    title = mergedTitle,
                    notes = mergedNotes
                )
                if (mergedPinned) {
                    runCatching { setExcursionPinned(current.id, true, ringStore) }
                        .onFailure { e -> Log.w(TAG, "Coalesce re-pin failed for excursion ${current.id}", e) }
                }
            } else {
                current = next
            }
        }

        // Clean up standalone closed, unpinned, untouched < 3m Wi-Fi blips after the 90s grace period,
        // prune expired or rotated-out unpinned excursions, restore knownPlaceId = 0 in ringStore
        // across kept excursions (manual, pinned, or >= 3m), and ensure pinned excursions hold their full span.
        val retentionWindowSec = ringStore.getArchiveWindowSec(0)
        for (exc in getExcursions()) {
            val endSec = exc.endEpochSec
            if (endSec != null) {
                val duration = endSec - exc.startEpochSec
                val hasNotes = getTimelineNotesInRange(exc.startEpochSec, endSec).isNotEmpty()
                if (!exc.isPinned) {
                    val ringSlots = ringStore.queryRange(0, exc.startEpochSec, endSec)
                    val recordedSampleSpanSec = if (ringSlots.isEmpty()) {
                        0L
                    } else {
                        (ringSlots.last().bucketEpochSec - ringSlots.first().bucketEpochSec) + 15L
                    }
                    val closedBlip = isAutoDiscardableBlip(
                        excursion = exc,
                        slices = getSlicesForExcursion(exc.id),
                        nowEpochSec = nowSec,
                        hasTimelineNotes = hasNotes,
                        recordedSampleSpanSec = recordedSampleSpanSec,
                        recordedSlotCount = ringSlots.size
                    )
                    val expiredByClock = (nowSec - endSec) > retentionWindowSec
                    val rotatedOutOfRing = (nowSec - endSec) > MICRO_EXCURSION_COALESCE_GAP_SEC &&
                        ringSlots.isEmpty()
                    if (closedBlip || expiredByClock || rotatedOutOfRing) {
                        deleteExcursion(exc.id)
                        continue
                    }
                }
                if (exc.isManual || exc.isPinned || hasNotes || duration >= AUTO_TRIP_MIN_DURATION_SEC) {
                    ringStore.clearKnownPlaceInRange(exc.startEpochSec, endSec)
                }
            } else {
                val lastOpenSlot = ringStore.queryRange(0, exc.startEpochSec, nowSec)
                    .lastOrNull { it.knownPlaceId == 0 }
                if (lastOpenSlot != null) {
                    val lastSliceEnd = getSlicesForExcursion(exc.id).lastOrNull()?.endEpochSec ?: 0L
                    if (lastOpenSlot.bucketEpochSec > lastSliceEnd) {
                        updateOngoingExcursionEnd(exc.id, lastOpenSlot.bucketEpochSec, closeExcursion = false)
                    }
                }
            }
            if (exc.isPinned) {
                val summary = inspectPinnedHeadersForExcursion(db, exc.id)
                if (!summary.hasUnreadableRow) {
                    val endSecForPin = exc.endEpochSec ?: nowSec
                    val ringSlots = ringStore.queryRange(0, exc.startEpochSec, endSecForPin)
                    if (ringSlots.isNotEmpty() || summary.totalSlotCount == 0) {
                        val resolvedSlots = resolveSlotsForExcursion(exc.id, ringStore)
                        if (resolvedSlots.size > summary.totalSlotCount) {
                            runCatching { setExcursionPinned(exc.id, true, ringStore) }
                                .onFailure { e -> Log.w(TAG, "Coalesce pin refresh failed for excursion ${exc.id}", e) }
                        }
                    }
                }
            }
        }
        pruneExpiredUnpinnedTimelineNotes(retentionWindowSec, nowSec)
        startLegacyPinnedCompactionIfNeeded()
    }

    fun updateOngoingExcursionEnd(
        excursionId: Long,
        latestEpochSec: Long,
        closeExcursion: Boolean,
        ringStore: AqlRingBufferStore? = null
    ) {
        val db = writableDatabase
        val excStartSec = readableDatabase.rawQuery(
            "SELECT start_epoch_sec FROM excursion WHERE id = ? LIMIT 1",
            arrayOf(excursionId.toString())
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else latestEpochSec }
        val clampedEndSec = maxOf(excStartSec, latestEpochSec)
        if (closeExcursion) {
            val cv = ContentValues().apply { put("end_epoch_sec", clampedEndSec) }
            db.update("excursion", cv, "id = ?", arrayOf(excursionId.toString()))
        }
        // Extend the final slice of this excursion so the partition remains contiguous
        db.rawQuery(
            "SELECT id, start_epoch_sec FROM session_slice WHERE excursion_id = ? ORDER BY end_epoch_sec DESC, id DESC LIMIT 1",
            arrayOf(excursionId.toString())
        ).use { c ->
            if (c.moveToFirst()) {
                val sliceId = c.getLong(0)
                val startSec = c.getLong(1)
                if (clampedEndSec >= startSec) {
                    val sliceCv = ContentValues().apply { put("end_epoch_sec", clampedEndSec) }
                    db.update("session_slice", sliceCv, "id = ?", arrayOf(sliceId.toString()))
                }
            }
        }
        if (closeExcursion && ringStore != null) {
            val isPinned = readableDatabase.rawQuery(
                "SELECT is_pinned FROM excursion WHERE id = ? LIMIT 1",
                arrayOf(excursionId.toString())
            ).use { c -> c.moveToFirst() && c.getInt(0) != 0 }
            if (isPinned) {
                setExcursionPinned(excursionId, true, ringStore)
            }
        }
    }

    fun getExcursions(): List<ExcursionRecord> {
        val list = mutableListOf<ExcursionRecord>()
        readableDatabase.rawQuery(
            "SELECT id, device_id, start_epoch_sec, end_epoch_sec, is_pinned, title, notes, is_manual FROM excursion ORDER BY start_epoch_sec DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val endSec = if (c.isNull(3)) null else c.getLong(3)
                list.add(
                    ExcursionRecord(
                        id = c.getLong(0),
                        deviceId = c.getLong(1),
                        startEpochSec = c.getLong(2),
                        endEpochSec = endSec,
                        isPinned = c.getInt(4) != 0,
                        title = c.getString(5),
                        notes = c.getString(6),
                        isManual = c.getInt(7) != 0
                    )
                )
            }
        }
        return list
    }

    fun getSlicesForExcursion(excursionId: Long): List<SessionSliceRecord> {
        val list = mutableListOf<SessionSliceRecord>()
        readableDatabase.rawQuery(
            """
            SELECT id, excursion_id, start_epoch_sec, end_epoch_sec, include_in_export, label, notes
            FROM session_slice
            WHERE excursion_id = ?
            ORDER BY start_epoch_sec ASC, id ASC
            """.trimIndent(),
            arrayOf(excursionId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    SessionSliceRecord(
                        id = c.getLong(0),
                        excursionId = c.getLong(1),
                        startEpochSec = c.getLong(2),
                        endEpochSec = c.getLong(3),
                        includeInExport = c.getInt(4) != 0,
                        label = c.getString(5),
                        notes = c.getString(6)
                    )
                )
            }
        }
        return list
    }

    /**
     * Shared-Divider Split: Splits `sliceId` at `splitEpochSec` into two contiguous adjacent slices
     * (`[start, splitEpochSec]` and `[splitEpochSec, end]`).
     */
    fun splitSliceAt(
        sliceId: Long,
        splitEpochSec: Long,
        @Suppress("UNUSED_PARAMETER") ringStore: AqlRingBufferStore? = null,
        newRightSliceLabel: String? = null
    ): Boolean {
        val db = writableDatabase
        val target = readableDatabase.rawQuery(
            "SELECT id, excursion_id, start_epoch_sec, end_epoch_sec, include_in_export, label, notes FROM session_slice WHERE id = ?",
            arrayOf(sliceId.toString())
        ).use { c ->
            if (!c.moveToFirst()) return false
            SessionSliceRecord(
                c.getLong(0), c.getLong(1), c.getLong(2), c.getLong(3),
                c.getInt(4) != 0, c.getString(5), c.getString(6)
            )
        }
        val alignedSplit = (splitEpochSec / 15L) * 15L
        if (alignedSplit <= target.startEpochSec || alignedSplit >= target.endEpochSec) {
            return false
        }
        db.beginTransaction()
        try {
            val existingCount = readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM session_slice WHERE excursion_id = ?",
                arrayOf(target.excursionId.toString())
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 1 }

            val updateCv = ContentValues().apply { put("end_epoch_sec", alignedSplit) }
            db.update("session_slice", updateCv, "id = ?", arrayOf(target.id.toString()))

            val resolvedRightLabel = newRightSliceLabel
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: "Segment ${existingCount + 1}"
            val insertCv = ContentValues().apply {
                put("excursion_id", target.excursionId)
                put("start_epoch_sec", alignedSplit)
                put("end_epoch_sec", target.endEpochSec)
                put("include_in_export", if (target.includeInExport) 1 else 0)
                put("label", resolvedRightLabel)
                put("notes", "")
            }
            db.insert("session_slice", null, insertCv)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return true
    }

    /**
     * Shared-Divider Boundary Nudge/Drag: Moves the shared boundary between `leftSliceId` and `rightSliceId`
     * to `newBoundaryEpochSec` while preserving strict non-overlapping contiguity.
     */
    fun moveSharedDivider(
        leftSliceId: Long,
        rightSliceId: Long,
        newBoundaryEpochSec: Long,
        @Suppress("UNUSED_PARAMETER") ringStore: AqlRingBufferStore? = null
    ): Boolean {
        val aligned = (newBoundaryEpochSec / 15L) * 15L
        val db = writableDatabase
        val slices = readableDatabase.rawQuery(
            "SELECT id, start_epoch_sec, end_epoch_sec FROM session_slice WHERE id IN (?, ?)",
            arrayOf(leftSliceId.toString(), rightSliceId.toString())
        ).use { c ->
            val map = mutableMapOf<Long, Pair<Long, Long>>()
            while (c.moveToNext()) {
                map[c.getLong(0)] = c.getLong(1) to c.getLong(2)
            }
            map
        }
        val left = slices[leftSliceId] ?: return false
        val right = slices[rightSliceId] ?: return false
        if (aligned <= left.first || aligned >= right.second) return false

        db.beginTransaction()
        try {
            val leftCv = ContentValues().apply { put("end_epoch_sec", aligned) }
            val rightCv = ContentValues().apply { put("start_epoch_sec", aligned) }
            db.update("session_slice", leftCv, "id = ?", arrayOf(leftSliceId.toString()))
            db.update("session_slice", rightCv, "id = ?", arrayOf(rightSliceId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return true
    }

    /**
     * Merges `leftSliceId` and `rightSliceId` back into a single contiguous slice.
     */
    fun mergeAdjacentSlices(
        leftSliceId: Long,
        rightSliceId: Long,
        @Suppress("UNUSED_PARAMETER") ringStore: AqlRingBufferStore? = null
    ): Boolean {
        val db = writableDatabase
        val endMap = readableDatabase.rawQuery(
            "SELECT id, end_epoch_sec FROM session_slice WHERE id IN (?, ?)",
            arrayOf(leftSliceId.toString(), rightSliceId.toString())
        ).use { c ->
            val map = mutableMapOf<Long, Long>()
            while (c.moveToNext()) {
                map[c.getLong(0)] = c.getLong(1)
            }
            map
        }
        if (!endMap.containsKey(leftSliceId)) return false
        val rightEnd = endMap[rightSliceId] ?: return false

        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("end_epoch_sec", rightEnd)
            }
            db.update("session_slice", cv, "id = ?", arrayOf(leftSliceId.toString()))
            db.delete("session_slice", "id = ?", arrayOf(rightSliceId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return true
    }

    /**
     * Trims the start of `excursionId` forward to `newStartEpochSec` (15s-aligned), deleting any slices
     * that ended at or before `newStartEpochSec` and clamping any slice that spans across it.
     */
    fun trimExcursionStart(
        excursionId: Long,
        newStartEpochSec: Long,
        ringStore: AqlRingBufferStore? = null
    ): Boolean = trimExcursionStartWithResult(excursionId, newStartEpochSec, ringStore) == TrimExcursionResult.TRIMMED

    /**
     * Trims the start of `excursionId` forward to `newStartEpochSec` (15s-aligned), returning a
     * typed [TrimExcursionResult] distinguishing out-of-bounds vs unreadable pinned payloads.
     */
    fun trimExcursionStartWithResult(
        excursionId: Long,
        newStartEpochSec: Long,
        ringStore: AqlRingBufferStore? = null
    ): TrimExcursionResult = trimExcursionBoundary(excursionId, newStartEpochSec, isStart = true, ringStore = ringStore)

    /**
     * Trims the end of `excursionId` backward to `newEndEpochSec` (15s-aligned), deleting any slices
     * that started at or after `newEndEpochSec` and clamping any slice that spans across it.
     */
    fun trimExcursionEnd(
        excursionId: Long,
        newEndEpochSec: Long,
        ringStore: AqlRingBufferStore? = null
    ): Boolean = trimExcursionEndWithResult(excursionId, newEndEpochSec, ringStore) == TrimExcursionResult.TRIMMED

    /**
     * Trims the end of `excursionId` backward to `newEndEpochSec` (15s-aligned), returning a
     * typed [TrimExcursionResult] distinguishing out-of-bounds vs unreadable pinned payloads.
     */
    fun trimExcursionEndWithResult(
        excursionId: Long,
        newEndEpochSec: Long,
        ringStore: AqlRingBufferStore? = null
    ): TrimExcursionResult = trimExcursionBoundary(excursionId, newEndEpochSec, isStart = false, ringStore = ringStore)

    private fun trimExcursionBoundary(
        excursionId: Long,
        boundaryEpochSec: Long,
        isStart: Boolean,
        ringStore: AqlRingBufferStore?
    ): TrimExcursionResult {
        val aligned = (boundaryEpochSec / 15L) * 15L
        val exc = getExcursions().firstOrNull { it.id == excursionId } ?: return TrimExcursionResult.OUTSIDE_BOUNDS
        val slices = getSlicesForExcursion(excursionId)
        val effectiveEnd = exc.endEpochSec ?: slices.lastOrNull()?.endEpochSec ?: return TrimExcursionResult.OUTSIDE_BOUNDS
        if (aligned <= exc.startEpochSec || aligned >= effectiveEnd) return TrimExcursionResult.OUTSIDE_BOUNDS

        val newStartSec = if (isStart) aligned else exc.startEpochSec
        val newEndSec = if (isStart) effectiveEnd else aligned
        val liveRingSlots = if (exc.isPinned && ringStore != null) {
            ringStore.queryRange(0, exc.startEpochSec, effectiveEnd)
        } else {
            emptyList()
        }

        val db = writableDatabase
        return try {
            db.beginTransaction()
            try {
                if (exc.isPinned) {
                    val summary = inspectPinnedHeadersForExcursion(db, excursionId)
                    val canTrimPinnedInPlace = summary.rowCount > 0 && exc.endEpochSec != null && (
                        ringStore == null ||
                            liveRingSlots.isEmpty() || (
                                !summary.hasUnreadableRow &&
                                    liveRingSlots.size <= summary.totalSlotCount &&
                                    summary.minStartEpochSec <= liveRingSlots.first().bucketEpochSec &&
                                    summary.maxEndEpochSec >= liveRingSlots.last().bucketEpochSec
                                )
                        )
                    if (canTrimPinnedInPlace) {
                        val trimmedOk = trimPinnedBlobsInTransaction(db, excursionId, newStartSec, newEndSec)
                        if (!trimmedOk) {
                            return TrimExcursionResult.UNREADABLE_PINNED_DATA
                        }
                    } else if (ringStore != null) {
                        val strictPinned = getPinnedSlotsForExcursionStrictInRange(db, excursionId, newStartSec, newEndSec)
                        if (strictPinned is PinnedSliceCodec.DecodeResult.Unreadable) {
                            return TrimExcursionResult.UNREADABLE_PINNED_DATA
                        }
                        val mergedByEpoch = mutableMapOf<Long, AqlRingBufferStore.RingSlotRecord>()
                        for (slot in liveRingSlots) {
                            if (slot.bucketEpochSec in newStartSec..newEndSec) {
                                mergedByEpoch[slot.bucketEpochSec] = slot
                            }
                        }
                        for (slot in (strictPinned as PinnedSliceCodec.DecodeResult.Success).slots) {
                            mergedByEpoch[slot.bucketEpochSec] = slot
                        }
                        replacePinnedBlobs(
                            db = db,
                            excursionId = excursionId,
                            startSec = newStartSec,
                            endSec = newEndSec,
                            slots = mergedByEpoch.values.sortedBy { it.bucketEpochSec }
                        )
                    }
                }

                for (s in slices) {
                    val dropSlice = if (isStart) (s.endEpochSec <= aligned) else (s.startEpochSec >= aligned)
                    val clampSlice = if (isStart) (s.startEpochSec < aligned) else (s.endEpochSec > aligned)
                    if (dropSlice) {
                        db.delete("session_slice", "id = ?", arrayOf(s.id.toString()))
                    } else if (clampSlice) {
                        val field = if (isStart) "start_epoch_sec" else "end_epoch_sec"
                        val cv = ContentValues().apply { put(field, aligned) }
                        db.update("session_slice", cv, "id = ?", arrayOf(s.id.toString()))
                    }
                }
                val excField = if (isStart) "start_epoch_sec" else "end_epoch_sec"
                val excCv = ContentValues().apply { put(excField, aligned) }
                db.update("excursion", excCv, "id = ?", arrayOf(excursionId.toString()))
                db.setTransactionSuccessful()
                TrimExcursionResult.TRIMMED
            } finally {
                db.endTransaction()
            }
        } catch (e: SQLiteException) {
            Log.w(TAG, "Trim failed for excursion $excursionId", e)
            TrimExcursionResult.STORAGE_ERROR
        }
    }

    fun updateSliceMetadata(
        sliceId: Long,
        label: String,
        notes: String,
        includeInExport: Boolean = true
    ) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("label", label)
            put("notes", notes)
            put("include_in_export", if (includeInExport) 1 else 0)
        }
        db.update("session_slice", cv, "id = ?", arrayOf(sliceId.toString()))
    }

    private fun insertPinnedBlob(
        db: SQLiteDatabase,
        excursionId: Long,
        sliceId: Long?,
        startSec: Long,
        endSec: Long,
        blob: ByteArray
    ) {
        val pinCv = ContentValues().apply {
            put("excursion_id", excursionId)
            if (sliceId == null) putNull("slice_id") else put("slice_id", sliceId)
            put("start_epoch_sec", startSec)
            put("end_epoch_sec", endSec)
            put("raw_samples_payload", blob)
        }
        db.insertOrThrow("pinned_slice_data", null, pinCv)
    }

    private fun dedupeSlotsByEpoch(
        slots: List<AqlRingBufferStore.RingSlotRecord>
    ): List<AqlRingBufferStore.RingSlotRecord> {
        if (slots.size <= 1) return slots
        val byEpoch = LinkedHashMap<Long, AqlRingBufferStore.RingSlotRecord>(slots.size)
        for (slot in slots) {
            byEpoch[slot.bucketEpochSec] = slot
        }
        return byEpoch.values.sortedBy { it.bucketEpochSec }
    }

    private fun replacePinnedBlobs(
        db: SQLiteDatabase,
        excursionId: Long,
        startSec: Long,
        endSec: Long,
        slots: List<AqlRingBufferStore.RingSlotRecord>,
        writeCompressed: Boolean = PinnedSliceCodec.ENABLE_AQL2_WRITES
    ) {
        val deduped = dedupeSlotsByEpoch(slots)
        db.delete("pinned_slice_data", "excursion_id = ?", arrayOf(excursionId.toString()))
        val rowBlobs = PinnedSliceCodec.encodeRowBlobs(deduped, writeCompressed = writeCompressed)
        if (rowBlobs.isEmpty()) {
            val emptyBlob = if (writeCompressed) {
                PinnedSliceCodec.encode(emptyList())
            } else {
                PinnedSliceCodec.encodeLegacyAqlp(emptyList())
            }
            insertPinnedBlob(db, excursionId, null, startSec, endSec, emptyBlob)
        } else {
            for (row in rowBlobs) {
                insertPinnedBlob(db, excursionId, null, row.startEpochSec, row.endEpochSec, row.payload)
            }
        }
    }

    private fun inspectPinnedHeadersForExcursion(
        db: SQLiteDatabase,
        excursionId: Long
    ): PinnedHeaderSummary {
        var rowCount = 0
        var minStart = Long.MAX_VALUE
        var maxEnd = Long.MIN_VALUE
        var totalSlots = 0
        var hasUnreadable = false
        db.rawQuery(
            """
            SELECT start_epoch_sec, end_epoch_sec, substr(raw_samples_payload, 1, 16), length(raw_samples_payload)
            FROM pinned_slice_data
            WHERE excursion_id = ?
            """.trimIndent(),
            arrayOf(excursionId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                rowCount++
                minStart = minOf(minStart, c.getLong(0))
                maxEnd = maxOf(maxEnd, c.getLong(1))
                val prefix = c.getBlob(2)
                val byteLen = c.getInt(3)
                if (prefix == null) {
                    hasUnreadable = true
                } else {
                    when (val res = PinnedSliceCodec.inspectHeader(prefix, byteLen)) {
                        is PinnedSliceCodec.HeaderReadResult.Valid -> totalSlots += res.slotCount
                        PinnedSliceCodec.HeaderReadResult.Unreadable -> hasUnreadable = true
                    }
                }
            }
        }
        return PinnedHeaderSummary(
            rowCount = rowCount,
            minStartEpochSec = minStart,
            maxEndEpochSec = maxEnd,
            totalSlotCount = totalSlots,
            hasUnreadableRow = hasUnreadable
        )
    }

    /**
     * Reads `raw_samples_payload` for a single `pinned_slice_data` row safely even when a legacy
     * pre-split row exceeds Android's 2 MB `CursorWindow` ceiling. Rows `<= SAFE_DIRECT_BLOB_READ_BYTES`
     * are supplied inline via [inlineBlob] with zero extra queries; larger rows are assembled in
     * `BLOB_CHUNK_READ_BYTES` pieces via `substr(...)` inside the caller's active transaction.
     */
    private fun resolvePinnedRowBlob(
        db: SQLiteDatabase,
        rowId: Long,
        inlineBlob: ByteArray?,
        totalBytes: Int
    ): ByteArray? {
        if (inlineBlob != null) return inlineBlob
        if (totalBytes <= 0 || totalBytes > MAX_SAFE_PINNED_BLOB_BYTES) return null
        val out = ByteArray(totalBytes)
        var offset = 0
        while (offset < totalBytes) {
            val toRead = minOf(BLOB_CHUNK_READ_BYTES, totalBytes - offset)
            val piece = db.rawQuery(
                "SELECT substr(raw_samples_payload, ?, ?) FROM pinned_slice_data WHERE id = ?",
                arrayOf((offset + 1).toString(), toRead.toString(), rowId.toString())
            ).use { c ->
                if (c.moveToFirst()) c.getBlob(0) else null
            } ?: return null
            if (piece.size != toRead) return null
            System.arraycopy(piece, 0, out, offset, toRead)
            offset += toRead
        }
        return out
    }

    private fun getPinnedSlotsForExcursionStrict(
        db: SQLiteDatabase,
        excursionId: Long
    ): PinnedSliceCodec.DecodeResult {
        val mergedByEpoch = mutableMapOf<Long, AqlRingBufferStore.RingSlotRecord>()
        db.rawQuery(
            """
            SELECT id,
                   CASE WHEN length(raw_samples_payload) <= $SAFE_DIRECT_BLOB_READ_BYTES THEN raw_samples_payload ELSE NULL END,
                   length(raw_samples_payload)
            FROM pinned_slice_data
            WHERE excursion_id = ?
            ORDER BY id ASC
            """.trimIndent(),
            arrayOf(excursionId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val blob = resolvePinnedRowBlob(db, c.getLong(0), c.getBlob(1), c.getInt(2))
                    ?: return PinnedSliceCodec.DecodeResult.Unreadable
                when (val decoded = PinnedSliceCodec.decodeStrict(blob)) {
                    PinnedSliceCodec.DecodeResult.Unreadable -> return PinnedSliceCodec.DecodeResult.Unreadable
                    is PinnedSliceCodec.DecodeResult.Success -> {
                        for (slot in decoded.slots) {
                            mergedByEpoch[slot.bucketEpochSec] = slot
                        }
                    }
                }
            }
        }
        return PinnedSliceCodec.DecodeResult.Success(mergedByEpoch.values.sortedBy { it.bucketEpochSec })
    }

    private fun getPinnedSlotsForExcursionStrictInRange(
        db: SQLiteDatabase,
        excursionId: Long,
        startEpochSec: Long,
        endEpochSec: Long
    ): PinnedSliceCodec.DecodeResult {
        val mergedByEpoch = mutableMapOf<Long, AqlRingBufferStore.RingSlotRecord>()
        db.rawQuery(
            """
            SELECT id,
                   CASE WHEN length(raw_samples_payload) <= $SAFE_DIRECT_BLOB_READ_BYTES THEN raw_samples_payload ELSE NULL END,
                   length(raw_samples_payload)
            FROM pinned_slice_data
            WHERE excursion_id = ? AND end_epoch_sec >= ? AND start_epoch_sec <= ?
            ORDER BY id ASC
            """.trimIndent(),
            arrayOf(excursionId.toString(), startEpochSec.toString(), endEpochSec.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val blob = resolvePinnedRowBlob(db, c.getLong(0), c.getBlob(1), c.getInt(2))
                    ?: return PinnedSliceCodec.DecodeResult.Unreadable
                when (val decoded = PinnedSliceCodec.decodeRangeStrict(blob, startEpochSec, endEpochSec)) {
                    PinnedSliceCodec.DecodeResult.Unreadable -> return PinnedSliceCodec.DecodeResult.Unreadable
                    is PinnedSliceCodec.DecodeResult.Success -> {
                        for (slot in decoded.slots) {
                            mergedByEpoch[slot.bucketEpochSec] = slot
                        }
                    }
                }
            }
        }
        return PinnedSliceCodec.DecodeResult.Success(mergedByEpoch.values.sortedBy { it.bucketEpochSec })
    }

    /**
     * Returns the total slot count stored in `pinned_slice_data` for [excursionId] by reading only
     * the 16-byte blob header prefix (`O(1)` per row, no decompression).
     */
    fun getPinnedSlotCountForExcursion(excursionId: Long): Int =
        inspectPinnedHeadersForExcursion(readableDatabase, excursionId).totalSlotCount

    /**
     * Trims existing `pinned_slice_data` rows for [excursionId] to `[newStartSec, newEndSec]`
     * inside an active caller transaction. Returns `false` if any boundary row is unreadable so
     * the caller rolls back the entire trim atomically.
     */
    private fun trimPinnedBlobsInTransaction(
        db: SQLiteDatabase,
        excursionId: Long,
        newStartSec: Long,
        newEndSec: Long
    ): Boolean {
        // Drop whole rows completely outside the new span without reading their blobs.
        db.delete(
            "pinned_slice_data",
            "excursion_id = ? AND (end_epoch_sec < ? OR start_epoch_sec > ?)",
            arrayOf(excursionId.toString(), newStartSec.toString(), newEndSec.toString())
        )
        // Only boundary rows (plus legacy AQLP rows when AQL2 writes are active) need re-encoding.
        val boundaryRows = ArrayList<Pair<Long, ByteArray>>()
        val upgradeLegacySql = if (PinnedSliceCodec.ENABLE_AQL2_WRITES) {
            " OR substr(raw_samples_payload, 1, 4) = X'41514C50'"
        } else {
            ""
        }
        db.rawQuery(
            """
            SELECT id,
                   CASE WHEN length(raw_samples_payload) <= $SAFE_DIRECT_BLOB_READ_BYTES THEN raw_samples_payload ELSE NULL END,
                   length(raw_samples_payload)
            FROM pinned_slice_data
            WHERE excursion_id = ?
              AND (start_epoch_sec < ? OR end_epoch_sec > ?$upgradeLegacySql)
            ORDER BY id ASC
            """.trimIndent(),
            arrayOf(excursionId.toString(), newStartSec.toString(), newEndSec.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val rowId = c.getLong(0)
                val blob = resolvePinnedRowBlob(db, rowId, c.getBlob(1), c.getInt(2)) ?: return false
                boundaryRows.add(rowId to blob)
            }
        }
        for ((rowId, blob) in boundaryRows) {
            when (val trimmed = PinnedSliceCodec.trimRange(blob, newStartSec, newEndSec)) {
                PinnedSliceCodec.TrimResult.Unreadable -> return false
                PinnedSliceCodec.TrimResult.Empty -> {
                    db.delete("pinned_slice_data", "id = ?", arrayOf(rowId.toString()))
                }
                is PinnedSliceCodec.TrimResult.Trimmed -> {
                    db.delete("pinned_slice_data", "id = ?", arrayOf(rowId.toString()))
                    for (row in trimmed.rows) {
                        insertPinnedBlob(db, excursionId, null, row.startEpochSec, row.endEpochSec, row.payload)
                    }
                }
            }
        }
        val anyRemaining = db.rawQuery(
            "SELECT 1 FROM pinned_slice_data WHERE excursion_id = ? LIMIT 1",
            arrayOf(excursionId.toString())
        ).use { it.moveToFirst() }
        if (!anyRemaining) {
            val emptyBlob = if (PinnedSliceCodec.ENABLE_AQL2_WRITES) {
                PinnedSliceCodec.encode(emptyList())
            } else {
                PinnedSliceCodec.encodeLegacyAqlp(emptyList())
            }
            insertPinnedBlob(db, excursionId, null, newStartSec, newEndSec, emptyBlob)
        }
        return true
    }

    private fun findEligibleLegacyExcursionIds(db: SQLiteDatabase): List<Long> {
        val ids = ArrayList<Long>()
        db.rawQuery(
            """
            SELECT DISTINCT p.excursion_id
            FROM pinned_slice_data p
            INNER JOIN excursion e ON e.id = p.excursion_id
            WHERE e.is_pinned != 0 AND substr(p.raw_samples_payload, 1, 4) = X'41514C50'
            ORDER BY p.excursion_id ASC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                if (!skippedLegacyExcursionIds.contains(id)) {
                    ids.add(id)
                }
            }
        }
        return ids
    }

    /**
     * Re-encodes any eligible pinned legacy uncompressed `AQLP` rows in `pinned_slice_data` into
     * compact chunked `AQL2` rows one excursion at a time (performing compression outside DB locks
     * with optimistic concurrency verification on commit), then optionally runs `VACUUM` if
     * `auto_vacuum` is disabled. Returns the number of legacy rows compacted.
     */
    fun compactLegacyPinnedBlobs(reclaimSpace: Boolean = true): Int {
        if (legacyCompactionCancelled) return 0
        val db = writableDatabase
        val legacyExcursionIds = findEligibleLegacyExcursionIds(db)
        if (legacyExcursionIds.isEmpty()) {
            legacyAqlpCompactionChecked = true
            return 0
        }

        var compactedRows = 0
        var skippedForConcurrentChange = false
        for (excursionId in legacyExcursionIds) {
            if (legacyCompactionCancelled) break
            val res = try {
                compactSingleLegacyExcursion(db, excursionId)
            } catch (e: Exception) {
                Log.w(TAG, "Skipping failing legacy compaction for excursion $excursionId", e)
                skippedLegacyExcursionIds.add(excursionId)
                -2
            }
            if (res > 0) {
                compactedRows += res
            } else if (res == -1) {
                skippedForConcurrentChange = true
            }
        }

        if (!legacyCompactionCancelled && !skippedForConcurrentChange) {
            val remaining = runCatching { findEligibleLegacyExcursionIds(db) }.getOrDefault(listOf(-1L))
            if (remaining.isEmpty()) {
                legacyAqlpCompactionChecked = true
            }
        }
        if (reclaimSpace && compactedRows > 0 && !legacyCompactionCancelled && !db.inTransaction()) {
            val autoVacuumMode = runCatching {
                db.rawQuery("PRAGMA auto_vacuum", null).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else 0
                }
            }.getOrDefault(0)
            if (autoVacuumMode != 1) {
                runCatching { db.execSQL("VACUUM") }
            }
        }
        return compactedRows
    }

    /**
     * Compacts one legacy `AQLP` excursion with compression performed outside any write transaction
     * and optimistic concurrency validation before commit:
     * - Returns `> 0` (number of legacy rows replaced) on successful commit.
     * - Returns `0` if the excursion has no legacy rows or compaction was cancelled.
     * - Returns `-1` if a concurrent user edit (delete, unpin, trim, or re-pin) modified the
     *   excursion or its `pinned_slice_data` rows while compressing, aborting the stale write.
     * - Returns `-2` if any pinned row for this excursion is unreadable/unsupported (permanently
     *   skipped for this process without modifying stored rows).
     */
    internal fun compactSingleLegacyExcursionForTesting(
        excursionId: Long,
        onBeforeCommit: (() -> Unit)? = null
    ): Int = compactSingleLegacyExcursion(writableDatabase, excursionId, onBeforeCommit)

    private fun compactSingleLegacyExcursion(
        db: SQLiteDatabase,
        excursionId: Long,
        onBeforeCommit: (() -> Unit)? = null
    ): Int {
        if (legacyCompactionCancelled) return 0

        // 1. Snapshot excursion bounds and pinned rows inside a consistent read transaction.
        var excSnap: Triple<Boolean, Long, Long?>? = null
        val snapFingerprints = ArrayList<PinnedRowFingerprint>()
        val mergedByEpoch = mutableMapOf<Long, AqlRingBufferStore.RingSlotRecord>()
        var legacyCount = 0
        var unreadable = false

        db.beginTransaction()
        try {
            excSnap = readExcursionPinSnapshot(db, excursionId)
            if (excSnap?.first == true) {
                db.rawQuery(
                    """
                    SELECT id, start_epoch_sec, end_epoch_sec,
                           CASE WHEN length(raw_samples_payload) <= $SAFE_DIRECT_BLOB_READ_BYTES THEN raw_samples_payload ELSE NULL END,
                           length(raw_samples_payload)
                    FROM pinned_slice_data
                    WHERE excursion_id = ?
                    ORDER BY id ASC
                    """.trimIndent(),
                    arrayOf(excursionId.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        val rowId = c.getLong(0)
                        val rowStart = c.getLong(1)
                        val rowEnd = c.getLong(2)
                        val blob = resolvePinnedRowBlob(db, rowId, c.getBlob(3), c.getInt(4))
                        if (blob == null) {
                            unreadable = true
                            break
                        }
                        snapFingerprints.add(PinnedRowFingerprint(rowId, rowStart, rowEnd, blob.size))
                        if (PinnedSliceCodec.isLegacyAqlpBlob(blob)) {
                            legacyCount++
                        }
                        when (val decoded = PinnedSliceCodec.decodeStrict(blob)) {
                            PinnedSliceCodec.DecodeResult.Unreadable -> {
                                unreadable = true
                                break
                            }
                            is PinnedSliceCodec.DecodeResult.Success -> {
                                for (slot in decoded.slots) {
                                    mergedByEpoch[slot.bucketEpochSec] = slot
                                }
                            }
                        }
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        if (unreadable) {
            skippedLegacyExcursionIds.add(excursionId)
            return -2
        }
        val validExcSnap = excSnap ?: return 0
        if (!validExcSnap.first || legacyCount == 0 || snapFingerprints.isEmpty()) return 0

        // 2. Compress entirely in memory with no DB lock held.
        val sortedSlots = mergedByEpoch.values.sortedBy { it.bucketEpochSec }
        val encodedRows = PinnedSliceCodec.encodeRowBlobs(sortedSlots, writeCompressed = true)
        val fallbackStart = validExcSnap.second
        val fallbackEnd = validExcSnap.third ?: sortedSlots.lastOrNull()?.bucketEpochSec ?: fallbackStart

        onBeforeCommit?.invoke()
        if (legacyCompactionCancelled) return 0

        // 3. Re-verify excursion + row fingerprints atomically inside a short write transaction.
        db.beginTransaction()
        try {
            val currentExcSnap = readExcursionPinSnapshot(db, excursionId)
            if (currentExcSnap == null || currentExcSnap != validExcSnap) {
                return -1
            }
            val currentFingerprints = readPinnedRowFingerprints(db, excursionId)
            if (currentFingerprints != snapFingerprints) {
                return -1
            }
            db.delete("pinned_slice_data", "excursion_id = ?", arrayOf(excursionId.toString()))
            if (encodedRows.isEmpty()) {
                insertPinnedBlob(db, excursionId, null, fallbackStart, fallbackEnd, PinnedSliceCodec.encode(emptyList()))
            } else {
                for (row in encodedRows) {
                    insertPinnedBlob(db, excursionId, null, row.startEpochSec, row.endEpochSec, row.payload)
                }
            }
            db.setTransactionSuccessful()
            return legacyCount
        } finally {
            db.endTransaction()
        }
    }

    private fun readExcursionPinSnapshot(db: SQLiteDatabase, excursionId: Long): Triple<Boolean, Long, Long?>? =
        db.rawQuery(
            "SELECT is_pinned, start_epoch_sec, end_epoch_sec FROM excursion WHERE id = ? LIMIT 1",
            arrayOf(excursionId.toString())
        ).use { c ->
            if (!c.moveToFirst()) return null
            val isPinned = c.getInt(0) != 0
            val startSec = c.getLong(1)
            val endSec = if (c.isNull(2)) null else c.getLong(2)
            Triple(isPinned, startSec, endSec)
        }

    private fun readPinnedRowFingerprints(db: SQLiteDatabase, excursionId: Long): List<PinnedRowFingerprint> {
        val out = ArrayList<PinnedRowFingerprint>()
        db.rawQuery(
            """
            SELECT id, start_epoch_sec, end_epoch_sec, length(raw_samples_payload)
            FROM pinned_slice_data
            WHERE excursion_id = ?
            ORDER BY id ASC
            """.trimIndent(),
            arrayOf(excursionId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(PinnedRowFingerprint(c.getLong(0), c.getLong(1), c.getLong(2), c.getInt(3)))
            }
        }
        return out
    }

    /**
     * Checks whether any eligible pinned legacy `AQLP` rows exist and, when
     * [PinnedSliceCodec.ENABLE_AQL2_WRITES] (or [force]) is true, launches a single short-lived
     * low-priority daemon thread to compact them off the main thread without blocking startup.
     *
     * Returns `true` if a background worker thread was started.
     */
    fun startLegacyPinnedCompactionIfNeeded(
        force: Boolean = false,
        onComplete: ((Int) -> Unit)? = null
    ): Boolean {
        if (legacyCompactionCancelled) return false
        if (!force && (!PinnedSliceCodec.ENABLE_AQL2_WRITES || legacyAqlpCompactionChecked)) {
            return false
        }
        val eligible = findEligibleLegacyExcursionIds(readableDatabase)
        if (eligible.isEmpty()) {
            legacyAqlpCompactionChecked = true
            return false
        }
        if (!legacyCompactionRunning.compareAndSet(false, true)) {
            return false
        }
        val worker = Thread({
            var compacted = 0
            try {
                compacted = runCatching { compactLegacyPinnedBlobs(reclaimSpace = true) }.getOrDefault(0)
            } finally {
                legacyCompactionThread = null
                legacyCompactionRunning.set(false)
                onComplete?.invoke(compacted)
            }
        }, "aql-pinned-compact").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
        legacyCompactionThread = worker
        worker.start()
        return true
    }

    fun setExcursionPinned(excursionId: Long, isPinned: Boolean, ringStore: AqlRingBufferStore? = null): Boolean {
        val db = writableDatabase
        val exc = if (isPinned && ringStore != null) {
            getExcursions().firstOrNull { it.id == excursionId }
        } else {
            null
        }
        val endSec = exc?.let { it.endEpochSec ?: (System.currentTimeMillis() / 1000L) }
        val ringSlots = if (exc != null && endSec != null && ringStore != null) {
            ringStore.queryRange(0, exc.startEpochSec, endSec)
        } else {
            emptyList()
        }

        return try {
            db.beginTransaction()
            try {
                val cv = ContentValues().apply { put("is_pinned", if (isPinned) 1 else 0) }
                db.update("excursion", cv, "id = ?", arrayOf(excursionId.toString()))
                if (isPinned) {
                    if (exc != null && endSec != null) {
                        when (val strictExisting = getPinnedSlotsForExcursionStrict(db, excursionId)) {
                            PinnedSliceCodec.DecodeResult.Unreadable -> {
                                // Preserve unreadable/unsupported payloads untouched; is_pinned stays set.
                            }
                            is PinnedSliceCodec.DecodeResult.Success -> {
                                val mergedByEpoch = mutableMapOf<Long, AqlRingBufferStore.RingSlotRecord>()
                                for (slot in ringSlots) {
                                    if (slot.bucketEpochSec in exc.startEpochSec..endSec) {
                                        mergedByEpoch[slot.bucketEpochSec] = slot
                                    }
                                }
                                for (slot in strictExisting.slots) {
                                    if (slot.bucketEpochSec in exc.startEpochSec..endSec) {
                                        mergedByEpoch[slot.bucketEpochSec] = slot
                                    }
                                }
                                replacePinnedBlobs(
                                    db = db,
                                    excursionId = excursionId,
                                    startSec = exc.startEpochSec,
                                    endSec = endSec,
                                    slots = mergedByEpoch.values.sortedBy { it.bucketEpochSec }
                                )
                            }
                        }
                    }
                } else {
                    db.delete("pinned_slice_data", "excursion_id = ?", arrayOf(excursionId.toString()))
                }
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        } catch (e: SQLiteException) {
            Log.w(TAG, "Failed to update pinned state for excursion $excursionId", e)
            false
        }
    }

    fun renameExcursion(excursionId: Long, newTitle: String) {
        val clean = newTitle.trim().ifEmpty { "Trip" }
        val cv = ContentValues().apply { put("title", clean) }
        writableDatabase.update("excursion", cv, "id = ?", arrayOf(excursionId.toString()))
    }

    fun deleteExcursion(excursionId: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("pinned_slice_data", "excursion_id = ?", arrayOf(excursionId.toString()))
            db.delete("session_slice", "excursion_id = ?", arrayOf(excursionId.toString()))
            db.delete("excursion", "id = ?", arrayOf(excursionId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getPinnedSlotsForExcursion(excursionId: Long): List<AqlRingBufferStore.RingSlotRecord>? {
        val db = readableDatabase
        val mergedByEpoch = mutableMapOf<Long, AqlRingBufferStore.RingSlotRecord>()
        var found = false
        var rowIndex = 0
        db.beginTransaction()
        try {
            db.rawQuery(
                """
                SELECT id,
                       CASE WHEN length(raw_samples_payload) <= $SAFE_DIRECT_BLOB_READ_BYTES THEN raw_samples_payload ELSE NULL END,
                       length(raw_samples_payload)
                FROM pinned_slice_data
                WHERE excursion_id = ?
                ORDER BY id ASC
                """.trimIndent(),
                arrayOf(excursionId.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    found = true
                    val blob = resolvePinnedRowBlob(db, c.getLong(0), c.getBlob(1), c.getInt(2))
                    if (blob != null) {
                        AqlRingBufferStore.decodePinnedBlob(blob).forEach { slot ->
                            mergedByEpoch[slot.bucketEpochSec] = slot
                        }
                    }
                    onPinnedReadRowHookForTesting?.invoke(rowIndex)
                    rowIndex++
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return if (found) mergedByEpoch.values.sortedBy { it.bucketEpochSec } else null
    }

    /**
     * Range-indexed pinned slot query that skips non-overlapping SQLite rows and non-overlapping
     * `AQL2` chunks without decompressing them, wrapped in a read transaction for snapshot consistency.
     */
    fun getPinnedSlotsForExcursionInRange(
        excursionId: Long,
        startEpochSec: Long,
        endEpochSec: Long
    ): List<AqlRingBufferStore.RingSlotRecord> {
        if (endEpochSec < startEpochSec) return emptyList()
        val db = readableDatabase
        val mergedByEpoch = mutableMapOf<Long, AqlRingBufferStore.RingSlotRecord>()
        var rowIndex = 0
        db.beginTransaction()
        try {
            db.rawQuery(
                """
                SELECT id,
                       CASE WHEN length(raw_samples_payload) <= $SAFE_DIRECT_BLOB_READ_BYTES THEN raw_samples_payload ELSE NULL END,
                       length(raw_samples_payload)
                FROM pinned_slice_data
                WHERE excursion_id = ? AND end_epoch_sec >= ? AND start_epoch_sec <= ?
                ORDER BY id ASC
                """.trimIndent(),
                arrayOf(excursionId.toString(), startEpochSec.toString(), endEpochSec.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val blob = resolvePinnedRowBlob(db, c.getLong(0), c.getBlob(1), c.getInt(2))
                    if (blob != null) {
                        PinnedSliceCodec.decodeRange(blob, startEpochSec, endEpochSec).forEach { slot ->
                            mergedByEpoch[slot.bucketEpochSec] = slot
                        }
                    }
                    onPinnedReadRowHookForTesting?.invoke(rowIndex)
                    rowIndex++
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return mergedByEpoch.values.sortedBy { it.bucketEpochSec }
    }

    fun isExcursionOutsideRingWindow(
        exc: ExcursionRecord,
        ringStore: AqlRingBufferStore,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): Boolean {
        val retentionWindowSec = ringStore.getArchiveWindowSec(0)
        val endSec = exc.endEpochSec ?: nowEpochSec
        val ringCutoffSec = nowEpochSec - retentionWindowSec
        if (exc.startEpochSec < ringCutoffSec) return true
        val summary = inspectPinnedHeadersForExcursion(readableDatabase, exc.id)
        if (summary.hasUnreadableRow) return true
        if (summary.totalSlotCount > 0) {
            val liveRingSlots = ringStore.queryRange(0, exc.startEpochSec, endSec)
            if (liveRingSlots.size < summary.totalSlotCount) return true
        }
        return false
    }

    fun createImportedExcursion(
        deviceId: Long,
        startEpochSec: Long,
        endEpochSec: Long,
        title: String,
        notes: String,
        isPinned: Boolean,
        slices: List<ImportedSliceSpec>,
        pinnedSlots: List<AqlRingBufferStore.RingSlotRecord>? = null
    ): Long {
        val db = writableDatabase
        val safeEnd = endEpochSec.coerceAtLeast(startEpochSec)
        val cleanTitle = title.trim().ifEmpty { "Imported Trip" }
        val cleanSlices = if (slices.isNotEmpty()) {
            slices
        } else {
            listOf(
                ImportedSliceSpec(
                    startEpochSec = startEpochSec,
                    endEpochSec = safeEnd.coerceAtLeast(startEpochSec + 15L),
                    label = DEFAULT_SLICE_LABEL,
                    notes = "",
                    includeInExport = true
                )
            )
        }
        val sortedPinnedSlots = if (isPinned && pinnedSlots != null) {
            dedupeSlotsByEpoch(pinnedSlots)
        } else {
            null
        }

        db.beginTransaction()
        try {
            val excCv = ContentValues().apply {
                put("device_id", deviceId)
                put("start_epoch_sec", startEpochSec)
                put("end_epoch_sec", safeEnd)
                put("is_pinned", if (isPinned) 1 else 0)
                put("title", cleanTitle)
                put("notes", notes)
                put("is_manual", 1)
            }
            val excursionId = db.insert("excursion", null, excCv)
            for (slice in cleanSlices) {
                val sliceCv = ContentValues().apply {
                    put("excursion_id", excursionId)
                    put("start_epoch_sec", slice.startEpochSec)
                    put("end_epoch_sec", slice.endEpochSec.coerceAtLeast(slice.startEpochSec))
                    put("include_in_export", if (slice.includeInExport) 1 else 0)
                    put("label", slice.label.trim().ifEmpty { DEFAULT_SLICE_LABEL })
                    put("notes", slice.notes)
                }
                db.insert("session_slice", null, sliceCv)
            }
            if (sortedPinnedSlots != null) {
                replacePinnedBlobs(db, excursionId, startEpochSec, safeEnd, sortedPinnedSlots)
            }
            db.setTransactionSuccessful()
            return excursionId
        } finally {
            db.endTransaction()
        }
    }

    fun resolveSlotsForExcursion(
        excursionId: Long,
        ringStore: AqlRingBufferStore
    ): List<AqlRingBufferStore.RingSlotRecord> {
        val exc = getExcursions().firstOrNull { it.id == excursionId } ?: return emptyList()
        val endSec = exc.endEpochSec ?: (System.currentTimeMillis() / 1000L)
        val mergedByEpoch = mutableMapOf<Long, AqlRingBufferStore.RingSlotRecord>()

        ringStore.queryRange(0, exc.startEpochSec, endSec).forEach { slot ->
            mergedByEpoch[slot.bucketEpochSec] = slot
        }
        if (exc.isPinned) {
            getPinnedSlotsForExcursion(excursionId)?.forEach { slot ->
                if (slot.bucketEpochSec in exc.startEpochSec..endSec) {
                    mergedByEpoch[slot.bucketEpochSec] = slot
                }
            }
        }
        return mergedByEpoch.values.sortedBy { it.bucketEpochSec }
    }

    fun addTimelineNote(
        timestampEpochSec: Long,
        text: String,
        createdEpochSec: Long = System.currentTimeMillis() / 1000L
    ): TimelineNoteRecord {
        val cleanText = text.trim().ifEmpty { DEFAULT_QUICK_NOTE_TEXT }
        val cv = ContentValues().apply {
            put("timestamp_epoch_sec", timestampEpochSec)
            put("text", cleanText)
            put("created_epoch_sec", createdEpochSec)
        }
        val id = writableDatabase.insert("timeline_note", null, cv)
        return TimelineNoteRecord(id, timestampEpochSec, cleanText, createdEpochSec)
    }

    fun updateTimelineNote(noteId: Long, text: String) {
        val cleanText = text.trim().ifEmpty { DEFAULT_QUICK_NOTE_TEXT }
        val cv = ContentValues().apply { put("text", cleanText) }
        writableDatabase.update("timeline_note", cv, "id = ?", arrayOf(noteId.toString()))
    }

    fun deleteTimelineNote(noteId: Long) {
        writableDatabase.delete("timeline_note", "id = ?", arrayOf(noteId.toString()))
    }

    fun getTimelineNotesInRange(
        startEpochSec: Long,
        endEpochSec: Long
    ): List<TimelineNoteRecord> {
        val list = mutableListOf<TimelineNoteRecord>()
        readableDatabase.rawQuery(
            """
            SELECT id, timestamp_epoch_sec, text, created_epoch_sec
            FROM timeline_note
            WHERE timestamp_epoch_sec >= ? AND timestamp_epoch_sec <= ?
            ORDER BY timestamp_epoch_sec ASC, id ASC
            """.trimIndent(),
            arrayOf(startEpochSec.toString(), endEpochSec.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    TimelineNoteRecord(
                        id = c.getLong(0),
                        timestampEpochSec = c.getLong(1),
                        text = c.getString(2),
                        createdEpochSec = c.getLong(3)
                    )
                )
            }
        }
        return list
    }

    fun pruneExpiredUnpinnedTimelineNotes(
        retentionWindowSec: Long,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ) {
        val cutoffSec = nowSec - retentionWindowSec
        val staleNotes = mutableListOf<TimelineNoteRecord>()
        readableDatabase.rawQuery(
            """
            SELECT id, timestamp_epoch_sec, text, created_epoch_sec
            FROM timeline_note
            WHERE timestamp_epoch_sec < ?
            """.trimIndent(),
            arrayOf(cutoffSec.toString())
        ).use { c ->
            while (c.moveToNext()) {
                staleNotes.add(
                    TimelineNoteRecord(
                        id = c.getLong(0),
                        timestampEpochSec = c.getLong(1),
                        text = c.getString(2),
                        createdEpochSec = c.getLong(3)
                    )
                )
            }
        }
        if (staleNotes.isEmpty()) return
        val pinnedExcursions = getExcursions().filter { it.isPinned }
        val db = writableDatabase
        for (note in staleNotes) {
            val coveredByPinned = pinnedExcursions.any { exc ->
                note.timestampEpochSec in exc.startEpochSec..(exc.endEpochSec ?: nowSec)
            }
            if (!coveredByPinned) {
                db.delete("timeline_note", "id = ?", arrayOf(note.id.toString()))
            }
        }
    }

    fun upsertDailySummary(summary: DailySummaryRecord) {
        val cv = ContentValues().apply {
            put("device_id", summary.deviceId)
            put("local_date", summary.localDate)
            put("recorded_sec", summary.recordedSec)
            put("slot_count", summary.slotCount)
            put("hist_version", summary.histVersion)
            put("co2_mean", summary.co2Mean)
            put("co2_p50", summary.co2P50)
            put("co2_p95", summary.co2P95)
            put("co2_max", summary.co2Max)
            put("co2_peak_8h", summary.co2Peak8h)
            put("pm25_mean", summary.pm25Mean)
            put("pm25_p50", summary.pm25P50)
            put("pm25_p95", summary.pm25P95)
            put("pm25_max", summary.pm25Max)
            put("pm25_peak_8h", summary.pm25Peak8h)
            put("pm10_mean", summary.pm10Mean)
            put("pm10_max", summary.pm10Max)
            put("temp_c_min", summary.tempCMin)
            put("temp_c_mean", summary.tempCMean)
            put("temp_c_max", summary.tempCMax)
            put("humidity_mean", summary.humidityMean)
            put("co2_hist_blob", DailySummaryEngine.encodeHistogramBlob(summary.co2HistSlots, summary.histVersion))
            put("pm25_hist_blob", DailySummaryEngine.encodeHistogramBlob(summary.pm25HistSlots, summary.histVersion))
        }
        writableDatabase.insertWithOnConflict("daily_summary", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getDailySummariesForMonth(deviceId: Long, yearMonthPrefix: String): Map<String, DailySummaryRecord> {
        val cleanPrefix = yearMonthPrefix.trimEnd('-', '%')
        return queryDailySummaries(
            selection = "device_id = ? AND local_date LIKE ?",
            selectionArgs = arrayOf(deviceId.toString(), "$cleanPrefix-%")
        )
    }

    fun getDailySummariesInDateRange(
        deviceId: Long,
        startDateIso: String,
        endDateIso: String
    ): Map<String, DailySummaryRecord> = queryDailySummaries(
        selection = "device_id = ? AND local_date >= ? AND local_date <= ?",
        selectionArgs = arrayOf(deviceId.toString(), startDateIso, endDateIso)
    )

    private fun queryDailySummaries(
        selection: String,
        selectionArgs: Array<String>
    ): Map<String, DailySummaryRecord> {
        val out = LinkedHashMap<String, DailySummaryRecord>()
        readableDatabase.rawQuery(
            """
            SELECT device_id, local_date, recorded_sec, slot_count, hist_version,
                   co2_mean, co2_p50, co2_p95, co2_max, co2_peak_8h,
                   pm25_mean, pm25_p50, pm25_p95, pm25_max, pm25_peak_8h,
                   pm10_mean, pm10_max, temp_c_min, temp_c_mean, temp_c_max, humidity_mean,
                   co2_hist_blob, pm25_hist_blob
            FROM daily_summary
            WHERE $selection
            ORDER BY local_date ASC
            """.trimIndent(),
            selectionArgs
        ).use { c ->
            while (c.moveToNext()) {
                val co2Blob = c.getBlob(21)
                val pm25Blob = c.getBlob(22)
                val co2Decoded = DailySummaryEngine.decodeHistogramBlob(co2Blob)
                val pm25Decoded = DailySummaryEngine.decodeHistogramBlob(pm25Blob)
                val storedVersion = c.getInt(4)
                val resolvedVersion = co2Decoded?.version ?: pm25Decoded?.version ?: storedVersion
                val record = DailySummaryRecord(
                    deviceId = c.getLong(0),
                    localDate = c.getString(1),
                    recordedSec = c.getLong(2),
                    slotCount = c.getInt(3),
                    histVersion = resolvedVersion,
                    co2Mean = c.getFloat(5),
                    co2P50 = c.getInt(6),
                    co2P95 = c.getInt(7),
                    co2Max = c.getInt(8),
                    co2Peak8h = c.getInt(9),
                    co2HistSlots = co2Decoded?.slotCounts ?: IntArray(0),
                    pm25Mean = c.getFloat(10),
                    pm25P50 = c.getFloat(11),
                    pm25P95 = c.getFloat(12),
                    pm25Max = c.getInt(13),
                    pm25Peak8h = c.getFloat(14),
                    pm25HistSlots = pm25Decoded?.slotCounts ?: IntArray(0),
                    pm10Mean = c.getFloat(15),
                    pm10Max = c.getInt(16),
                    tempCMin = c.getFloat(17),
                    tempCMean = c.getFloat(18),
                    tempCMax = c.getFloat(19),
                    humidityMean = c.getFloat(20)
                )
                out[record.localDate] = record
            }
        }
        return out
    }

    fun getAvailableSummaryMonths(deviceId: Long): List<Pair<String, Int>> {
        val out = mutableListOf<Pair<String, Int>>()
        readableDatabase.rawQuery(
            """
            SELECT substr(local_date, 1, 7) AS ym, COUNT(*)
            FROM daily_summary
            WHERE device_id = ? AND slot_count > 0
            GROUP BY ym
            ORDER BY ym DESC
            """.trimIndent(),
            arrayOf(deviceId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(c.getString(0) to c.getInt(1))
            }
        }
        return out
    }

    fun getFinalizedLocalDates(
        deviceId: Long,
        startDateIso: String,
        endDateIso: String
    ): Set<String> {
        val out = HashSet<String>()
        readableDatabase.rawQuery(
            """
            SELECT local_date
            FROM daily_summary
            WHERE device_id = ? AND local_date >= ? AND local_date <= ?
            """.trimIndent(),
            arrayOf(deviceId.toString(), startDateIso, endDateIso)
        ).use { c ->
            while (c.moveToNext()) {
                out.add(c.getString(0))
            }
        }
        return out
    }

    fun deleteAllDailySummaries(deviceId: Long? = null) {
        if (deviceId == null) {
            writableDatabase.delete("daily_summary", null, null)
        } else {
            writableDatabase.delete("daily_summary", "device_id = ?", arrayOf(deviceId.toString()))
        }
    }

    companion object {
        private const val TAG = "MetadataDatabase"
        private const val SAFE_DIRECT_BLOB_READ_BYTES = 1_000_000
        private const val BLOB_CHUNK_READ_BYTES = 512 * 1024
        private const val MAX_SAFE_PINNED_BLOB_BYTES = 64 * 1024 * 1024
        const val DB_NAME = "android_aql_metadata.db"
        const val DB_VERSION = 4
        private val SQLITE_HEADER_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        private const val SQLITE_USER_VERSION_OFFSET = 60
        private const val SQLITE_HEADER_PROBE_BYTES = 64

        /**
         * Reads SQLite's big-endian `user_version` (`PRAGMA user_version`) directly from the
         * on-disk 64-byte file header without opening SQLite or creating journal/WAL files.
         * Returns `null` when the file is absent, unreadable, truncated, or not a SQLite 3 file.
         */
        fun readOnDiskSchemaVersion(dbFile: File): Int? {
            if (!dbFile.isFile || dbFile.length() < SQLITE_HEADER_PROBE_BYTES) return null
            return try {
                val header = ByteArray(SQLITE_HEADER_PROBE_BYTES)
                FileInputStream(dbFile).use { input ->
                    var offset = 0
                    while (offset < header.size) {
                        val read = input.read(header, offset, header.size - offset)
                        if (read <= 0) return null
                        offset += read
                    }
                }
                for (i in SQLITE_HEADER_MAGIC.indices) {
                    if (header[i] != SQLITE_HEADER_MAGIC[i]) return null
                }
                val o = SQLITE_USER_VERSION_OFFSET
                ((header[o].toInt() and 0xFF) shl 24) or
                    ((header[o + 1].toInt() and 0xFF) shl 16) or
                    ((header[o + 2].toInt() and 0xFF) shl 8) or
                    (header[o + 3].toInt() and 0xFF)
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Returns the on-disk SQLite schema version when it exceeds [DB_VERSION], or `null`
         * when the database is absent or supported by this build.
         */
        fun findUnsupportedNewerSchemaVersion(context: Context, dbName: String = DB_NAME): Int? {
            val version = readOnDiskSchemaVersion(context.getDatabasePath(dbName)) ?: return null
            return version.takeIf { it > DB_VERSION }
        }
        const val MICRO_EXCURSION_COALESCE_GAP_SEC = 90L
        const val AUTO_TRIP_MIN_DURATION_SEC = 180L
        const val AUTO_TRIP_MIN_RECORDED_SLOTS = 3
        const val AUTO_TRIP_TITLE_PREFIX = "Trip ("
        const val DEFAULT_SLICE_LABEL = "Unlabeled Trip Span"
        const val DEFAULT_QUICK_NOTE_TEXT = "📍 Marker"

        /**
         * Returns true when a closed auto-recorded excursion is safe to discard as a momentary
         * Wi-Fi dropout or signal-paused ghost trip: unpinned, not manually started/carved,
         * shorter than 3 minutes (by wall-clock duration or actual recorded sample span, or with
         * fewer than 3 distinct 15s buckets), past the 90-second coalesce grace window, and
         * untouched by user edits or timeline notes.
         */
        fun isAutoDiscardableBlip(
            excursion: ExcursionRecord,
            slices: List<SessionSliceRecord>,
            nowEpochSec: Long,
            hasTimelineNotes: Boolean = false,
            recordedSampleSpanSec: Long? = null,
            recordedSlotCount: Int? = null
        ): Boolean {
            if (excursion.isPinned || excursion.isManual || hasTimelineNotes) return false
            val endSec = excursion.endEpochSec ?: return false
            val wallDurationSec = (endSec - excursion.startEpochSec).coerceAtLeast(0L)
            val effectiveDurationSec = if (recordedSampleSpanSec != null) {
                minOf(wallDurationSec, recordedSampleSpanSec.coerceAtLeast(0L))
            } else {
                wallDurationSec
            }
            val sparseGhost = recordedSlotCount != null && recordedSlotCount < AUTO_TRIP_MIN_RECORDED_SLOTS
            if (effectiveDurationSec >= AUTO_TRIP_MIN_DURATION_SEC && !sparseGhost) return false
            if ((nowEpochSec - endSec) <= MICRO_EXCURSION_COALESCE_GAP_SEC) return false
            if (excursion.notes.isNotBlank() || !excursion.title.startsWith(AUTO_TRIP_TITLE_PREFIX)) return false
            if (slices.size > 1 || slices.any { it.label != DEFAULT_SLICE_LABEL || it.notes.isNotBlank() }) {
                return false
            }
            return true
        }

        /**
         * Associates timestamped timeline notes with contiguous slices using `[start, end)` for
         * non-final segments and `[start, end]` for the final segment so boundary notes appear once.
         */
        fun assignNotesToSlices(
            slices: List<SessionSliceRecord>,
            notes: List<TimelineNoteRecord>
        ): Map<Long, List<TimelineNoteRecord>> {
            if (slices.isEmpty() || notes.isEmpty()) return emptyMap()
            val out = LinkedHashMap<Long, MutableList<TimelineNoteRecord>>()
            for (note in notes) {
                val ts = note.timestampEpochSec
                val match = slices.withIndex().firstOrNull { (idx, slice) ->
                    if (idx < slices.lastIndex) {
                        ts >= slice.startEpochSec && ts < slice.endEpochSec
                    } else {
                        ts >= slice.startEpochSec && ts <= slice.endEpochSec
                    }
                }?.value ?: continue
                out.getOrPut(match.id) { mutableListOf() }.add(note)
            }
            return out
        }

        /**
         * Snaps [noteEpochSec] to the nearest [stepSec] grid boundary strictly inside
         * `(sliceStartEpochSec, sliceEndEpochSec)`, returning null if it falls on an endpoint.
         */
        fun computeAlignedSplitForNote(
            noteEpochSec: Long,
            sliceStartEpochSec: Long,
            sliceEndEpochSec: Long,
            stepSec: Long = 15L
        ): Long? {
            if (stepSec <= 0L) return null
            val aligned = ((noteEpochSec + stepSec / 2L) / stepSec) * stepSec
            return if (aligned > sliceStartEpochSec && aligned < sliceEndEpochSec) aligned else null
        }

        fun resolveSelectedExcursionId(
            excursions: List<ExcursionRecord>,
            currentSelectedId: Long?,
            lastSeenLatestId: Long?,
            isTripEditMode: Boolean
        ): Pair<Long?, Long?> {
            if (excursions.isEmpty()) return null to null
            val newestId = excursions.first().id
            if (lastSeenLatestId != null && newestId != lastSeenLatestId && !isTripEditMode) {
                return newestId to newestId
            }
            val picked = excursions.firstOrNull { it.id == currentSelectedId } ?: excursions.first()
            return picked.id to newestId
        }
    }
}
