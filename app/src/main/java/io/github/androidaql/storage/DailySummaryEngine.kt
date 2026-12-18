package io.github.androidaql.storage

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class HistogramMetric {
    PM25,
    CO2
}

data class DecodedHistogram(
    val version: Int,
    val slotCounts: IntArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecodedHistogram) return false
        return version == other.version && slotCounts.contentEquals(other.slotCounts)
    }

    override fun hashCode(): Int = 31 * version + slotCounts.contentHashCode()
}

/**
 * Strictly environmental per-day summary & histogram record stored beyond the 14-day ring window.
 * Contains zero GPS, speed, Wi-Fi, or Saved Place identifiers.
 */
data class DailySummaryRecord(
    val deviceId: Long,
    val localDate: String,
    val recordedSec: Long,
    val slotCount: Int,
    val histVersion: Int = DailySummaryEngine.HIST_VERSION_V1,
    val co2Mean: Float,
    val co2P50: Int,
    val co2P95: Int,
    val co2Max: Int,
    val co2Peak8h: Int,
    val co2HistSlots: IntArray,
    val pm25Mean: Float,
    val pm25P50: Float,
    val pm25P95: Float,
    val pm25Max: Int,
    val pm25Peak8h: Float,
    val pm25HistSlots: IntArray,
    val pm10Mean: Float,
    val pm10Max: Int,
    val tempCMin: Float,
    val tempCMean: Float,
    val tempCMax: Float,
    val humidityMean: Float
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DailySummaryRecord) return false
        return deviceId == other.deviceId &&
            localDate == other.localDate &&
            recordedSec == other.recordedSec &&
            slotCount == other.slotCount &&
            histVersion == other.histVersion &&
            co2Mean == other.co2Mean &&
            co2P50 == other.co2P50 &&
            co2P95 == other.co2P95 &&
            co2Max == other.co2Max &&
            co2Peak8h == other.co2Peak8h &&
            co2HistSlots.contentEquals(other.co2HistSlots) &&
            pm25Mean == other.pm25Mean &&
            pm25P50 == other.pm25P50 &&
            pm25P95 == other.pm25P95 &&
            pm25Max == other.pm25Max &&
            pm25Peak8h == other.pm25Peak8h &&
            pm25HistSlots.contentEquals(other.pm25HistSlots) &&
            pm10Mean == other.pm10Mean &&
            pm10Max == other.pm10Max &&
            tempCMin == other.tempCMin &&
            tempCMean == other.tempCMean &&
            tempCMax == other.tempCMax &&
            humidityMean == other.humidityMean
    }

    override fun hashCode(): Int {
        var result = deviceId.hashCode()
        result = 31 * result + localDate.hashCode()
        result = 31 * result + recordedSec.hashCode()
        result = 31 * result + slotCount
        result = 31 * result + histVersion
        result = 31 * result + co2HistSlots.contentHashCode()
        result = 31 * result + pm25HistSlots.contentHashCode()
        return result
    }
}

object DailySummaryEngine {

    const val HIST_BLOB_MAGIC_0: Byte = 'A'.code.toByte()
    const val HIST_BLOB_MAGIC_1: Byte = 'H'.code.toByte()
    const val HIST_VERSION_V1: Int = 1
    const val EIGHT_HOURS_SEC: Long = 28_800L
    const val MIN_SLOTS_FOR_8H_PEAK: Int = 960 // 4 hours of 15s slots

    val PM25_BIN_EDGES_V1: FloatArray = floatArrayOf(0f, 5f, 10f, 15f, 25f, 35f, 55f, 100f, 150f, 250f)
    val PM25_BIN_LABELS_V1: List<String> = listOf(
        "0-5", "5-10", "10-15", "15-25", "25-35", "35-55", "55-100", "100-150", "150+"
    )

    val CO2_BIN_EDGES_V1: FloatArray = floatArrayOf(
        400f, 600f, 800f, 1000f, 1200f, 1500f, 2000f, 3000f, 5000f, 6500f
    )
    val CO2_BIN_LABELS_V1: List<String> = listOf(
        "<600", "600-800", "800-1k", "1-1.2k", "1.2-1.5k", "1.5-2k", "2-3k", "3-5k", "5k+"
    )

    fun encodeHistogramBlob(slotCounts: IntArray, version: Int = HIST_VERSION_V1): ByteArray {
        val count = slotCounts.size.coerceIn(0, 255)
        val buf = ByteBuffer.allocate(4 + count * 2).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(HIST_BLOB_MAGIC_0)
        buf.put(HIST_BLOB_MAGIC_1)
        buf.put(version.toByte())
        buf.put(count.toByte())
        for (i in 0 until count) {
            buf.putShort(slotCounts[i].coerceIn(0, 65535).toShort())
        }
        return buf.array()
    }

    fun decodeHistogramBlob(blob: ByteArray): DecodedHistogram? {
        if (blob.size < 4) return null
        if (blob[0] != HIST_BLOB_MAGIC_0 || blob[1] != HIST_BLOB_MAGIC_1) return null
        val version = blob[2].toInt() and 0xFF
        val binCount = blob[3].toInt() and 0xFF
        if (blob.size != 4 + binCount * 2) return null
        val buf = ByteBuffer.wrap(blob, 4, binCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        val counts = IntArray(binCount)
        for (i in 0 until binCount) {
            counts[i] = buf.short.toInt() and 0xFFFF
        }
        return DecodedHistogram(version = version, slotCounts = counts)
    }

    fun binEdgesFor(metric: HistogramMetric, version: Int): FloatArray? {
        if (version != HIST_VERSION_V1) return null
        return when (metric) {
            HistogramMetric.PM25 -> PM25_BIN_EDGES_V1
            HistogramMetric.CO2 -> CO2_BIN_EDGES_V1
        }
    }

    fun binLabelsFor(metric: HistogramMetric, version: Int): List<String>? {
        if (version != HIST_VERSION_V1) return null
        return when (metric) {
            HistogramMetric.PM25 -> PM25_BIN_LABELS_V1
            HistogramMetric.CO2 -> CO2_BIN_LABELS_V1
        }
    }

    fun classifyValueToBinIndex(edges: FloatArray, value: Float): Int {
        val numBins = edges.size - 1
        if (numBins <= 0) return 0
        for (i in 0 until numBins - 1) {
            if (value < edges[i + 1]) return i
        }
        return numBins - 1
    }

    fun computeInterpolatedBinPosition(edges: FloatArray, value: Float): Float {
        val numBins = edges.size - 1
        if (numBins <= 0) return 0f
        if (value <= edges[0]) return 0f
        for (i in 0 until numBins) {
            val low = edges[i]
            val high = edges[i + 1]
            if (value <= high) {
                val span = max(1e-6f, high - low)
                return i.toFloat() + ((value - low) / span).coerceIn(0f, 1f)
            }
        }
        return numBins.toFloat()
    }

    fun estimateDurationAboveThresholdSec(
        edges: FloatArray,
        slotCounts: IntArray,
        threshold: Float,
        exactMax: Float,
        stepSec: Int = 15
    ): Long {
        if (exactMax < threshold) return 0L
        val numBins = min(slotCounts.size, edges.size - 1)
        var totalSlots = 0.0
        for (i in 0 until numBins) {
            val count = slotCounts[i]
            if (count <= 0) continue
            val low = edges[i]
            val high = edges[i + 1]
            if (low >= threshold) {
                totalSlots += count.toDouble()
            } else if (high > threshold) {
                val frac = ((high - threshold) / (high - low)).toDouble().coerceIn(0.0, 1.0)
                totalSlots += count.toDouble() * frac
            }
        }
        return (totalSlots * stepSec.toDouble()).roundToLong().coerceAtLeast(0L)
    }

    fun localDayEpochBounds(date: LocalDate, zoneId: ZoneId = ZoneId.systemDefault()): Pair<Long, Long> {
        val start = date.atStartOfDay(zoneId).toEpochSecond()
        val nextStart = date.plusDays(1).atStartOfDay(zoneId).toEpochSecond()
        return start to (nextStart - 1L)
    }

    fun localDayLengthSec(date: LocalDate, zoneId: ZoneId = ZoneId.systemDefault()): Long {
        val start = date.atStartOfDay(zoneId).toEpochSecond()
        val nextStart = date.plusDays(1).atStartOfDay(zoneId).toEpochSecond()
        return max(3600L, nextStart - start)
    }

    fun computeDailySummary(
        deviceId: Long,
        localDate: LocalDate,
        slots: List<AqlRingBufferStore.RingSlotRecord>,
        stepSec: Int = 15
    ): DailySummaryRecord? {
        if (slots.isEmpty()) return null
        val sorted = if (isSortedByBucket(slots)) slots else slots.sortedBy { it.bucketEpochSec }
        val n = sorted.size

        var co2Sum = 0L
        var co2Max = 0
        var pm25SumX10 = 0L
        var pm25Max = 0
        var pm10SumX10 = 0L
        var pm10Max = 0
        var tempMin = Float.POSITIVE_INFINITY
        var tempMax = Float.NEGATIVE_INFINITY
        var tempSum = 0.0
        var humSum = 0.0

        val co2Vals = IntArray(n)
        val pm25Vals = FloatArray(n)
        val co2Hist = IntArray(CO2_BIN_EDGES_V1.size - 1)
        val pm25Hist = IntArray(PM25_BIN_EDGES_V1.size - 1)

        for (i in 0 until n) {
            val s = sorted[i]
            co2Sum += s.co2PpmMean.toLong()
            co2Max = max(co2Max, s.co2PpmMax)
            co2Vals[i] = s.co2PpmMean
            co2Hist[classifyValueToBinIndex(CO2_BIN_EDGES_V1, s.co2PpmMean.toFloat())]++

            pm25SumX10 += s.pm25MeanX10.toLong()
            pm25Max = max(pm25Max, s.pm25Max)
            val pm25F = s.pm25Mean
            pm25Vals[i] = pm25F
            pm25Hist[classifyValueToBinIndex(PM25_BIN_EDGES_V1, pm25F)]++

            pm10SumX10 += s.pm10MeanX10.toLong()
            pm10Max = max(pm10Max, s.pm10Max)

            val t = s.tempCMean
            tempMin = min(tempMin, t)
            tempMax = max(tempMax, t)
            tempSum += t.toDouble()
            humSum += s.humidityPctMean.toDouble()
        }

        co2Vals.sort()
        pm25Vals.sort()

        val co2Mean = co2Sum.toFloat() / n.toFloat()
        val pm25Mean = (pm25SumX10.toFloat() / n.toFloat()) / 10.0f
        val (co2Peak8h, pm25Peak8h) = computePeak8hAverages(sorted, co2Mean, pm25Mean, stepSec)

        return DailySummaryRecord(
            deviceId = deviceId,
            localDate = localDate.toString(),
            recordedSec = n.toLong() * stepSec.toLong(),
            slotCount = n,
            histVersion = HIST_VERSION_V1,
            co2Mean = co2Mean,
            co2P50 = co2Vals[n / 2],
            co2P95 = co2Vals[((n - 1) * 0.95).toInt().coerceIn(0, n - 1)],
            co2Max = co2Max,
            co2Peak8h = co2Peak8h,
            co2HistSlots = co2Hist,
            pm25Mean = pm25Mean,
            pm25P50 = pm25Vals[n / 2],
            pm25P95 = pm25Vals[((n - 1) * 0.95).toInt().coerceIn(0, n - 1)],
            pm25Max = pm25Max,
            pm25Peak8h = pm25Peak8h,
            pm25HistSlots = pm25Hist,
            pm10Mean = (pm10SumX10.toFloat() / n.toFloat()) / 10.0f,
            pm10Max = pm10Max,
            tempCMin = if (tempMin.isFinite()) tempMin else 0f,
            tempCMean = (tempSum / n.toDouble()).toFloat(),
            tempCMax = if (tempMax.isFinite()) tempMax else 0f,
            humidityMean = (humSum / n.toDouble()).toFloat()
        )
    }

    /**
     * Scans completed local calendar days in [ringStore] strictly before [today] and persists
     * missing daily summaries into [metadataDb]. Runs lazily with zero extra background wakeups.
     */
    fun finalizeCompletedRingDays(
        ringStore: AqlRingBufferStore,
        metadataDb: MetadataDatabase,
        deviceId: Long = 1L,
        today: LocalDate = LocalDate.now(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Int {
        val bounds = ringStore.getPopulatedEpochBounds(0) ?: return 0
        val minDate = Instant.ofEpochSecond(bounds.first).atZone(zoneId).toLocalDate()
        val maxDate = Instant.ofEpochSecond(bounds.second).atZone(zoneId).toLocalDate()
        val lastCompletedDate = minOf(maxDate, today.minusDays(1L))
        if (lastCompletedDate.isBefore(minDate)) return 0

        val finalized = metadataDb.getFinalizedLocalDates(
            deviceId = deviceId,
            startDateIso = minDate.toString(),
            endDateIso = lastCompletedDate.toString()
        )

        var inserted = 0
        var cursor = minDate
        while (!cursor.isAfter(lastCompletedDate)) {
            val iso = cursor.toString()
            if (iso !in finalized) {
                val (dayStart, dayEnd) = localDayEpochBounds(cursor, zoneId)
                val daySlots = ringStore.queryRange(0, dayStart, dayEnd)
                val summary = computeDailySummary(deviceId, cursor, daySlots)
                if (summary != null) {
                    metadataDb.upsertDailySummary(summary)
                    inserted++
                }
            }
            cursor = cursor.plusDays(1L)
        }
        return inserted
    }

    private fun isSortedByBucket(slots: List<AqlRingBufferStore.RingSlotRecord>): Boolean {
        for (i in 1 until slots.size) {
            if (slots[i].bucketEpochSec < slots[i - 1].bucketEpochSec) return false
        }
        return true
    }

    private fun computePeak8hAverages(
        sorted: List<AqlRingBufferStore.RingSlotRecord>,
        overallCo2Mean: Float,
        overallPm25Mean: Float,
        stepSec: Int
    ): Pair<Int, Float> {
        val spanSec = sorted.last().bucketEpochSec - sorted.first().bucketEpochSec + stepSec
        if (spanSec < EIGHT_HOURS_SEC || sorted.size < MIN_SLOTS_FOR_8H_PEAK) {
            return overallCo2Mean.roundToInt() to overallPm25Mean
        }

        var left = 0
        var winCo2Sum = 0L
        var winPm25SumX10 = 0L
        var bestCo2Mean = -1.0
        var bestPm25Mean = -1.0
        var foundQualifiedWindow = false

        for (right in sorted.indices) {
            val s = sorted[right]
            winCo2Sum += s.co2PpmMean.toLong()
            winPm25SumX10 += s.pm25MeanX10.toLong()

            while (left < right && (s.bucketEpochSec - sorted[left].bucketEpochSec) >= EIGHT_HOURS_SEC) {
                val dropped = sorted[left]
                winCo2Sum -= dropped.co2PpmMean.toLong()
                winPm25SumX10 -= dropped.pm25MeanX10.toLong()
                left++
            }

            val count = right - left + 1
            if (count >= MIN_SLOTS_FOR_8H_PEAK) {
                foundQualifiedWindow = true
                val curCo2 = winCo2Sum.toDouble() / count.toDouble()
                val curPm25 = (winPm25SumX10.toDouble() / count.toDouble()) / 10.0
                if (curCo2 > bestCo2Mean) bestCo2Mean = curCo2
                if (curPm25 > bestPm25Mean) bestPm25Mean = curPm25
            }
        }

        return if (foundQualifiedWindow) {
            bestCo2Mean.roundToInt() to bestPm25Mean.toFloat()
        } else {
            overallCo2Mean.roundToInt() to overallPm25Mean
        }
    }
}
