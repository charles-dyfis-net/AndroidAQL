package io.github.androidaql

import io.github.androidaql.engine.RollingAverageTracker
import io.github.androidaql.storage.AqlRingBufferStore
import io.github.androidaql.storage.DailySummaryEngine
import io.github.androidaql.storage.HistogramMetric
import io.github.androidaql.ui.DualPaneSlicerView
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDate

class DailyHistoryAndRollingTest {

    private fun makeSlot(
        bucketSec: Long,
        co2: Int = 600,
        pm25X10: Int = 50,
        knownPlaceId: Int = 1,
        speedMpsX100: Int = AqlRingBufferStore.SENTINEL_UINT16
    ) = AqlRingBufferStore.RingSlotRecord(
        bucketEpochSec = bucketSec,
        sampleCount = 1,
        knownPlaceId = knownPlaceId,
        co2PpmMean = co2,
        co2PpmMin = co2,
        co2PpmMax = co2,
        pm25MeanX10 = pm25X10,
        pm25Max = (pm25X10 + 5) / 10,
        pm10MeanX10 = pm25X10 + 20,
        pm10Max = ((pm25X10 + 25) / 10),
        tempCMeanX10 = 215,
        humidityMeanX10 = 440,
        batteryPctLast = 90,
        rssiDbmLast = -55,
        speedMpsX100 = speedMpsX100,
        gpsAccuracyMX10 = AqlRingBufferStore.SENTINEL_UINT16
    )

    @Test
    fun testVersionedHistogramBlobCodecAndBinClassification() {
        val counts = intArrayOf(100, 200, 50, 12, 4, 2, 1, 0, 0)
        val blob = DailySummaryEngine.encodeHistogramBlob(counts, DailySummaryEngine.HIST_VERSION_V1)
        assertEquals(4 + counts.size * 2, blob.size)
        assertEquals('A'.code.toByte(), blob[0])
        assertEquals('H'.code.toByte(), blob[1])

        val decoded = DailySummaryEngine.decodeHistogramBlob(blob)
        assertNotNull(decoded)
        assertEquals(DailySummaryEngine.HIST_VERSION_V1, decoded!!.version)
        assertArrayEquals(counts, decoded.slotCounts)

        // Corrupt magic or truncated length returns null
        assertNull(DailySummaryEngine.decodeHistogramBlob(byteArrayOf(0, 1, 2)))
        val badMagic = blob.copyOf().apply { this[0] = 'X'.code.toByte() }
        assertNull(DailySummaryEngine.decodeHistogramBlob(badMagic))

        // Unknown future version decodes raw counts, while edge/label lookup returns null safely
        val v99 = DailySummaryEngine.encodeHistogramBlob(counts, version = 99)
        val decodedV99 = DailySummaryEngine.decodeHistogramBlob(v99)
        assertNotNull(decodedV99)
        assertEquals(99, decodedV99!!.version)
        assertNull(DailySummaryEngine.binEdgesFor(HistogramMetric.PM25, 99))
        assertNull(DailySummaryEngine.binLabelsFor(HistogramMetric.CO2, 99))

        // Check 9-bin classification edges
        val pmEdges = DailySummaryEngine.PM25_BIN_EDGES_V1
        assertEquals(0, DailySummaryEngine.classifyValueToBinIndex(pmEdges, 0f))
        assertEquals(0, DailySummaryEngine.classifyValueToBinIndex(pmEdges, 4.9f))
        assertEquals(1, DailySummaryEngine.classifyValueToBinIndex(pmEdges, 5.0f))
        assertEquals(3, DailySummaryEngine.classifyValueToBinIndex(pmEdges, 22.0f))
        assertEquals(8, DailySummaryEngine.classifyValueToBinIndex(pmEdges, 180.0f))

        val co2Edges = DailySummaryEngine.CO2_BIN_EDGES_V1
        assertEquals(0, DailySummaryEngine.classifyValueToBinIndex(co2Edges, 420f))
        assertEquals(2, DailySummaryEngine.classifyValueToBinIndex(co2Edges, 900f))
        assertEquals(3, DailySummaryEngine.classifyValueToBinIndex(co2Edges, 1000f))
        assertEquals(8, DailySummaryEngine.classifyValueToBinIndex(co2Edges, 5500f))
    }

    @Test
    fun testDailySummaryStatsPeak8hAndNonAlignedInterpolation() {
        val baseTs = 1_700_000_000L
        val slots = ArrayList<AqlRingBufferStore.RingSlotRecord>(5760)
        // 24 hours (5,760 slots @ 15s): hours 0..7 elevated CO2 = 1400 ppm & PM2.5 = 20.0;
        // hours 8..23 baseline CO2 = 600 ppm & PM2.5 = 5.0
        for (i in 0 until 5760) {
            val isElevated = i < 1920 // first 8 hours
            slots.add(
                makeSlot(
                    bucketSec = baseTs + i * 15L,
                    co2 = if (isElevated) 1400 else 600,
                    pm25X10 = if (isElevated) 200 else 50
                )
            )
        }

        val summary = DailySummaryEngine.computeDailySummary(
            deviceId = 1L,
            localDate = LocalDate.of(2026, 12, 16),
            slots = slots
        )
        assertNotNull(summary)
        summary!!
        assertEquals(5760, summary.slotCount)
        assertEquals(86_400L, summary.recordedSec)
        assertEquals(1400, summary.co2Peak8h)
        assertEquals(20.0f, summary.pm25Peak8h, 0.05f)
        assertEquals(600, summary.co2P50)
        assertEquals(1400, summary.co2P95)
        assertEquals(1400, summary.co2Max)
        assertEquals(5.0f, summary.pm25P50, 0.05f)
        assertEquals(20.0f, summary.pm25P95, 0.05f)

        // Non-bin-aligned threshold interpolation:
        // PM2.5 = 18 falls inside bin 3 [15..25] which holds 1,920 slots (8h).
        // Linear fraction above 18 is (25 - 18) / (25 - 15) = 0.7 -> 0.7 * 28,800s = 20,160s.
        val pmEstSec = DailySummaryEngine.estimateDurationAboveThresholdSec(
            DailySummaryEngine.PM25_BIN_EDGES_V1,
            summary.pm25HistSlots,
            threshold = 18f,
            exactMax = summary.pm25Max.toFloat()
        )
        assertEquals(20_160L, pmEstSec)

        // Interpolated vertical marker position inside bin 3 [15..25] for 18 -> 3.3
        val pos = DailySummaryEngine.computeInterpolatedBinPosition(DailySummaryEngine.PM25_BIN_EDGES_V1, 18f)
        assertEquals(3.3f, pos, 0.001f)

        // Partial <8h day falls back cleanly to overall recorded mean for peak8h
        val partialSlots = (0 until 400).map { makeSlot(baseTs + it * 15L, co2 = 950, pm25X10 = 120) }
        val partial = DailySummaryEngine.computeDailySummary(1L, LocalDate.of(2026, 12, 14), partialSlots)!!
        assertEquals(950, partial.co2Peak8h)
        assertEquals(12.0f, partial.pm25Peak8h, 0.05f)
    }

    @Test
    fun testChunkedRingQueryRangeAcrossWrapAroundAndActiveSlot() {
        val dir = Files.createTempDirectory("aql_chunk_ring_").toFile()
        try {
            val file = File(dir, "ring.aqlring")
            // Small ring of 16 slots @ 15s (window = 240s) so we force wrap-around cleanly
            val store = AqlRingBufferStore(
                file = file,
                deviceId = 1L,
                archiveSpecs = listOf(AqlRingBufferStore.ArchiveSpec(stepSec = 15, slotCount = 16))
            )
            // Start at slotIdx = 12 (12 * 15 = 180) and write 8 slots -> slots 12..15, then wraps to 0..3
            val startTs = 180L
            for (i in 0 until 8) {
                store.writeSample(
                    AqlRingBufferStore.RawSampleInput(
                        timestampEpochSec = startTs + i * 15L,
                        knownPlaceId = 1,
                        co2Ppm = 500 + i * 25,
                        pm25Ugm3 = 5 + i,
                        pm10Ugm3 = 10 + i,
                        tempC = 21.0f,
                        humidityPct = 45.0f
                    )
                )
            }
            // Note: last slot (i = 7, ts = 285) is still dirty in activeSlots (not flushed yet!)
            val bounds = store.getPopulatedEpochBounds(0)
            assertEquals(180L to 285L, bounds)

            val queried = store.queryRange(0, 180L, 285L)
            assertEquals(8, queried.size)
            assertEquals((0 until 8).map { 180L + it * 15L }, queried.map { it.bucketEpochSec })
            assertEquals((0 until 8).map { 500 + it * 25 }, queried.map { it.co2PpmMean })

            store.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun testRollingAverageTrackerEvictionSeedingAndFormatting() {
        val tracker = RollingAverageTracker()
        val nowSec = 1_700_000_000L

        // < 15 minutes of data suppresses rolling lines
        for (i in 0 until 10) {
            tracker.addSample(nowSec - 150L + i * 15L, co2Ppm = 700, pm25Ugm3 = 6)
        }
        val shortSnap = tracker.snapshot(nowSec)
        assertNull(shortSnap.pm25Mean24h)
        assertNull(RollingAverageTracker.formatExpandedLines(shortSnap))

        // Seed 24h from ring slots: first 16h @ CO2=600, PM2.5=5; last 8h @ CO2=1000, PM2.5=14
        val slots = ArrayList<AqlRingBufferStore.RingSlotRecord>(5760)
        val start24h = nowSec - 86_400L + 15L
        for (i in 0 until 5760) {
            val ts = start24h + i * 15L
            val inLast8h = ts > (nowSec - 28_800L)
            slots.add(
                makeSlot(
                    bucketSec = ts,
                    co2 = if (inLast8h) 1000 else 600,
                    pm25X10 = if (inLast8h) 140 else 50
                )
            )
        }
        tracker.seedFromRingSlots(slots, nowSec)
        val snap24 = tracker.snapshot(nowSec)
        assertNotNull(snap24.pm25Mean24h)
        assertEquals(8.0f, snap24.pm25Mean24h!!, 0.2f)
        assertEquals(733f, snap24.co2Mean24h!!.toFloat(), 15f)
        assertEquals(1000f, snap24.co2Mean8h!!.toFloat(), 10f)
        assertEquals(14.0f, snap24.pm25Mean8h!!, 0.2f)

        val formatted = RollingAverageTracker.formatExpandedLines(snap24)
        assertNotNull(formatted)
        assertTrue(formatted!!.contains("24h avg (24.0h)\n\u2003CO₂ "))
        assertTrue(formatted.contains(" • PM2.5 "))
        assertTrue(formatted.contains("\n8h avg (8.0h)\n\u2003CO₂ "))
        assertTrue(formatted.lines().last().contains(" • PM2.5 14.0 µg/m³"))
        assertTrue(formatted.lines().all { it.length <= 36 })
        assertTrue(!formatted.contains("WHO") && !formatted.contains("OSHA"))

        // Advancing clock by 16h expires the old 8h elevated block and leaves only tail in 24h
        val futureSnap = tracker.snapshot(nowSec + 16L * 3600L + 600L)
        assertNull(futureSnap.co2Mean8h)
        assertNull(futureSnap.pm25Mean8h)
        assertEquals(1000f, futureSnap.co2Mean24h!!.toFloat(), 15f)
    }

    @Test
    fun testDualPaneSlicerDecimationPreservesPeaksAndDropoutGaps() {
        val baseTs = 1_700_000_000L
        val slots = ArrayList<AqlRingBufferStore.RingSlotRecord>(5760)
        for (i in 0 until 5760) {
            // Omit slots 2000..2020 to create a >5m dropout gap
            if (i in 2000..2020) continue
            val isPeak = (i == 1234)
            slots.add(
                makeSlot(
                    bucketSec = baseTs + i * 15L,
                    co2 = if (isPeak) 2450 else 620,
                    pm25X10 = if (isPeak) 890 else 60
                )
            )
        }

        val indices = DualPaneSlicerView.decimateVisibleSlots(
            slots = slots,
            startIdx = 0,
            endIdx = slots.lastIndex,
            viewMinTs = baseTs,
            viewMaxTs = baseTs + 5759L * 15L,
            plotWidthPx = 400f,
            dropoutGraceSec = 45L
        )
        assertTrue("Expected decimated output <= 1650 points, got ${indices.size}", indices.size <= 1650)

        // Peak at co2 = 2450 must be preserved
        assertTrue(indices.any { slots[it].co2PpmMean == 2450 })

        // Gap endpoints around index 2000 must be preserved consecutively
        val gapPos = indices.indexOfFirst { slots[it].bucketEpochSec > baseTs + 2020L * 15L }
        assertTrue(gapPos > 0)
        val prevGapTs = slots[indices[gapPos - 1]].bucketEpochSec
        val nextGapTs = slots[indices[gapPos]].bucketEpochSec
        assertTrue((nextGapTs - prevGapTs) > 45L)
    }
}
