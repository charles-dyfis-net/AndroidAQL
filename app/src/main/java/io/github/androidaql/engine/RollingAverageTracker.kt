package io.github.androidaql.engine

import io.github.androidaql.storage.AqlRingBufferStore
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * O(1) in-memory circular accumulator over 288 x 5-minute buckets (24 hours) for ongoing
 * notification rolling readouts without disk scans or background wakeups.
 */
class RollingAverageTracker {

    data class RollingSnapshot(
        val pm25Mean24h: Float?,
        val co2Mean24h: Int?,
        val coveredSec24h: Long,
        val pm25Mean8h: Float?,
        val co2Mean8h: Int?,
        val coveredSec8h: Long
    )

    data class QuantizedRollingDisplay(
        val hours24: String,
        val co2_24Q: Int,
        val pm25_24Str: String,
        val hours8: String?,
        val co2_8Q: Int?,
        val pm25_8Str: String?
    )

    private class Bucket {
        var bucketIdx: Long = Long.MIN_VALUE
        var sampleCount: Long = 0L
        var co2Sum: Long = 0L
        var pm25SumX10: Long = 0L
        var coveredSec: Long = 0L
        var lastStepIdx: Long = Long.MIN_VALUE

        fun clear(newBucketIdx: Long = Long.MIN_VALUE) {
            bucketIdx = newBucketIdx
            sampleCount = 0L
            co2Sum = 0L
            pm25SumX10 = 0L
            coveredSec = 0L
            lastStepIdx = Long.MIN_VALUE
        }
    }

    private val buckets = Array(BUCKET_COUNT_24H) { Bucket() }
    private var headBucketIdx: Long = Long.MIN_VALUE

    private var total24hSamples: Long = 0L
    private var total24hCo2Sum: Long = 0L
    private var total24hPm25SumX10: Long = 0L
    private var total24hCoveredSec: Long = 0L

    private var total8hSamples: Long = 0L
    private var total8hCo2Sum: Long = 0L
    private var total8hPm25SumX10: Long = 0L
    private var total8hCoveredSec: Long = 0L

    @Synchronized
    fun reset() {
        for (b in buckets) b.clear()
        headBucketIdx = Long.MIN_VALUE
        total24hSamples = 0L
        total24hCo2Sum = 0L
        total24hPm25SumX10 = 0L
        total24hCoveredSec = 0L
        total8hSamples = 0L
        total8hCo2Sum = 0L
        total8hPm25SumX10 = 0L
        total8hCoveredSec = 0L
    }

    @Synchronized
    fun seedFromRingSlots(
        slots: List<AqlRingBufferStore.RingSlotRecord>,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        stepSec: Int = 15
    ) {
        reset()
        if (slots.isEmpty()) return
        val nowBucket = nowEpochSec / BUCKET_SEC
        val minBucket = nowBucket - BUCKET_COUNT_24H + 1L
        advanceHeadTo(nowBucket)
        for (slot in slots) {
            if (slot.sampleCount <= 0 || slot.co2PpmMean <= 0) continue
            val bIdx = slot.bucketEpochSec / BUCKET_SEC
            if (bIdx < minBucket || bIdx > nowBucket) continue
            addWeightedEntry(
                timestampEpochSec = slot.bucketEpochSec,
                co2Ppm = slot.co2PpmMean,
                pm25X10 = slot.pm25MeanX10,
                stepSec = stepSec.toLong()
            )
        }
    }

    @Synchronized
    fun addSample(
        timestampEpochSec: Long,
        co2Ppm: Int,
        pm25Ugm3: Int,
        stepSec: Long = 15L
    ) {
        if (co2Ppm <= 0) return
        addWeightedEntry(
            timestampEpochSec = timestampEpochSec,
            co2Ppm = co2Ppm,
            pm25X10 = (pm25Ugm3 * 10).coerceIn(0, 65535),
            stepSec = stepSec
        )
    }

    private fun addWeightedEntry(
        timestampEpochSec: Long,
        co2Ppm: Int,
        pm25X10: Int,
        stepSec: Long
    ) {
        val bIdx = timestampEpochSec / BUCKET_SEC
        if (headBucketIdx == Long.MIN_VALUE) {
            headBucketIdx = bIdx
        } else if (bIdx > headBucketIdx) {
            advanceHeadTo(bIdx)
        }

        val min24hIdx = headBucketIdx - BUCKET_COUNT_24H + 1L
        if (bIdx < min24hIdx) return

        val slotIdx = Math.floorMod(bIdx, BUCKET_COUNT_24H.toLong()).toInt()
        val bucket = buckets[slotIdx]
        if (bucket.bucketIdx != bIdx) {
            bucket.clear(bIdx)
        }

        val safeCo2 = co2Ppm.coerceAtLeast(0).toLong()
        val safePm25X10 = pm25X10.coerceAtLeast(0).toLong()
        bucket.sampleCount += 1L
        bucket.co2Sum += safeCo2
        bucket.pm25SumX10 += safePm25X10

        val stepIdx = timestampEpochSec / stepSec.coerceAtLeast(1L)
        var addedCovered = 0L
        if (bucket.lastStepIdx != stepIdx) {
            bucket.lastStepIdx = stepIdx
            val nextCovered = min(BUCKET_SEC, bucket.coveredSec + stepSec)
            addedCovered = nextCovered - bucket.coveredSec
            bucket.coveredSec = nextCovered
        }

        total24hSamples += 1L
        total24hCo2Sum += safeCo2
        total24hPm25SumX10 += safePm25X10
        total24hCoveredSec += addedCovered

        val min8hIdx = headBucketIdx - BUCKET_COUNT_8H + 1L
        if (bIdx >= min8hIdx) {
            total8hSamples += 1L
            total8hCo2Sum += safeCo2
            total8hPm25SumX10 += safePm25X10
            total8hCoveredSec += addedCovered
        }
    }

    private fun advanceHeadTo(targetBucketIdx: Long) {
        if (headBucketIdx == Long.MIN_VALUE) {
            headBucketIdx = targetBucketIdx
            return
        }
        val delta = targetBucketIdx - headBucketIdx
        if (delta <= 0L) return
        if (delta >= BUCKET_COUNT_24H.toLong()) {
            reset()
            headBucketIdx = targetBucketIdx
            return
        }

        for (step in 1..delta.toInt()) {
            val newHead = headBucketIdx + step
            // Evict bucket falling out of the 8h window (at newHead - BUCKET_COUNT_8H)
            val leaving8hIdx = newHead - BUCKET_COUNT_8H
            val leaving8hBucket = buckets[Math.floorMod(leaving8hIdx, BUCKET_COUNT_24H.toLong()).toInt()]
            if (leaving8hBucket.bucketIdx == leaving8hIdx) {
                total8hSamples = (total8hSamples - leaving8hBucket.sampleCount).coerceAtLeast(0L)
                total8hCo2Sum = (total8hCo2Sum - leaving8hBucket.co2Sum).coerceAtLeast(0L)
                total8hPm25SumX10 = (total8hPm25SumX10 - leaving8hBucket.pm25SumX10).coerceAtLeast(0L)
                total8hCoveredSec = (total8hCoveredSec - leaving8hBucket.coveredSec).coerceAtLeast(0L)
            }

            // Evict bucket falling out of the 24h window (at newHead - BUCKET_COUNT_24H)
            val leaving24hIdx = newHead - BUCKET_COUNT_24H
            val slot = Math.floorMod(newHead, BUCKET_COUNT_24H.toLong()).toInt()
            val oldBucket = buckets[slot]
            if (oldBucket.bucketIdx == leaving24hIdx || oldBucket.bucketIdx != Long.MIN_VALUE) {
                if (oldBucket.bucketIdx <= leaving24hIdx) {
                    total24hSamples = (total24hSamples - oldBucket.sampleCount).coerceAtLeast(0L)
                    total24hCo2Sum = (total24hCo2Sum - oldBucket.co2Sum).coerceAtLeast(0L)
                    total24hPm25SumX10 = (total24hPm25SumX10 - oldBucket.pm25SumX10).coerceAtLeast(0L)
                    total24hCoveredSec = (total24hCoveredSec - oldBucket.coveredSec).coerceAtLeast(0L)
                }
                oldBucket.clear(newHead)
            }
        }
        headBucketIdx = targetBucketIdx
    }

    @Synchronized
    fun snapshot(nowEpochSec: Long = System.currentTimeMillis() / 1000L): RollingSnapshot {
        val nowBucket = nowEpochSec / BUCKET_SEC
        if (headBucketIdx != Long.MIN_VALUE && nowBucket > headBucketIdx) {
            advanceHeadTo(nowBucket)
        }
        val pm25_24 = if (total24hSamples > 0L && total24hCoveredSec >= MIN_COVERAGE_FOR_DISPLAY_SEC) {
            (total24hPm25SumX10.toFloat() / total24hSamples.toFloat()) / 10.0f
        } else {
            null
        }
        val co2_24 = if (total24hSamples > 0L && total24hCoveredSec >= MIN_COVERAGE_FOR_DISPLAY_SEC) {
            (total24hCo2Sum.toDouble() / total24hSamples.toDouble()).roundToInt()
        } else {
            null
        }
        val pm25_8 = if (total8hSamples > 0L && total8hCoveredSec >= MIN_COVERAGE_FOR_DISPLAY_SEC) {
            (total8hPm25SumX10.toFloat() / total8hSamples.toFloat()) / 10.0f
        } else {
            null
        }
        val co2_8 = if (total8hSamples > 0L && total8hCoveredSec >= MIN_COVERAGE_FOR_DISPLAY_SEC) {
            (total8hCo2Sum.toDouble() / total8hSamples.toDouble()).roundToInt()
        } else {
            null
        }
        return RollingSnapshot(
            pm25Mean24h = pm25_24,
            co2Mean24h = co2_24,
            coveredSec24h = total24hCoveredSec,
            pm25Mean8h = pm25_8,
            co2Mean8h = co2_8,
            coveredSec8h = total8hCoveredSec
        )
    }

    companion object {
        const val BUCKET_SEC: Long = 300L
        const val BUCKET_COUNT_24H: Int = 288
        const val BUCKET_COUNT_8H: Int = 96
        const val MIN_COVERAGE_FOR_DISPLAY_SEC: Long = 900L // 15 minutes

        fun toQuantizedDisplay(snapshot: RollingSnapshot): QuantizedRollingDisplay? {
            val pm25 = snapshot.pm25Mean24h ?: return null
            val co2_24 = snapshot.co2Mean24h ?: return null
            if (snapshot.coveredSec24h < MIN_COVERAGE_FOR_DISPLAY_SEC) return null

            val h24 = quantizeHours(snapshot.coveredSec24h)
            val pmStr = String.format(Locale.US, "%.1f", (pm25 * 10f).roundToInt() / 10f)
            val co2_24Q = ((co2_24 + 5) / 10) * 10
            val co2_8 = snapshot.co2Mean8h
            val pm25_8 = snapshot.pm25Mean8h
            val has8h = co2_8 != null && pm25_8 != null && snapshot.coveredSec8h >= MIN_COVERAGE_FOR_DISPLAY_SEC
            return QuantizedRollingDisplay(
                hours24 = h24,
                co2_24Q = co2_24Q,
                pm25_24Str = pmStr,
                hours8 = if (has8h) quantizeHours(snapshot.coveredSec8h) else null,
                co2_8Q = if (has8h) ((co2_8!! + 5) / 10) * 10 else null,
                pm25_8Str = if (has8h) String.format(Locale.US, "%.1f", (pm25_8!! * 10f).roundToInt() / 10f) else null
            )
        }

        fun formatExpandedLines(snapshot: RollingSnapshot): String? {
            val q = toQuantizedDisplay(snapshot) ?: return null
            val line24 = "24h avg (${q.hours24})\n\u2003CO₂ ${q.co2_24Q} ppm • PM2.5 ${q.pm25_24Str} µg/m³"
            return if (q.hours8 != null && q.co2_8Q != null && q.pm25_8Str != null) {
                "$line24\n8h avg (${q.hours8})\n\u2003CO₂ ${q.co2_8Q} ppm • PM2.5 ${q.pm25_8Str} µg/m³"
            } else {
                line24
            }
        }

        private fun quantizeHours(sec: Long): String {
            val halfHours = ((sec.coerceAtLeast(0L) / 900L) + 1L) / 2L
            val roundedHours = (halfHours.toDouble() / 2.0).coerceAtLeast(0.5)
            return String.format(Locale.US, "%.1fh", roundedHours)
        }
    }
}
