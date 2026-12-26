package io.github.androidaql

import android.content.ContentValues
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.androidaql.export.XlsxExporter
import io.github.androidaql.export.XlsxImporter
import io.github.androidaql.storage.AqlRingBufferStore
import io.github.androidaql.storage.ImportedSliceSpec
import io.github.androidaql.storage.MetadataDatabase
import io.github.androidaql.storage.MonitorDevice
import io.github.androidaql.storage.PinnedSliceCodec
import io.github.androidaql.storage.TrimExcursionResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class MetadataDatabaseRotationTest {

    private fun compactSpecs() = listOf(
        AqlRingBufferStore.ArchiveSpec(stepSec = 15, slotCount = 64)
    )

    private fun writeRingSample(
        ringStore: AqlRingBufferStore,
        ts: Long,
        co2: Int,
        knownPlaceId: Int = 0
    ) {
        ringStore.writeSample(
            AqlRingBufferStore.RawSampleInput(
                timestampEpochSec = ts,
                knownPlaceId = knownPlaceId,
                co2Ppm = co2,
                pm25Ugm3 = 8,
                pm10Ugm3 = 12,
                tempC = 19.5f,
                humidityPct = 42.0f,
                batteryPct = 85,
                rssiDbm = -60,
                speedMps = if (knownPlaceId == 0) 1.4f else null,
                gpsAccuracyM = null
            )
        )
    }

    @Test
    fun testInProgressPinnedTripRetainsFullSpanAfterCloseAndRingRotation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "test_inprogress_pin_${System.nanoTime()}.db"
        val tmpDir = Files.createTempDirectory("aql_inprog_pin").toFile()
        val db = MetadataDatabase(context, dbName)
        val ringStore = AqlRingBufferStore(File(tmpDir, "ring.aqlring"), 1L, compactSpecs())
        try {
            db.upsertMonitorDevice("EC:4D:3E:7D:79:BC", "CGDN1", "Monitor")
            val exc = db.startExcursion(1L, 1500L, "Live Pinned Walk")
            for (ts in 1500L..1530L step 15L) {
                writeRingSample(ringStore, ts, 600 + (ts - 1500L).toInt())
                db.updateOngoingExcursionEnd(exc.id, ts, closeExcursion = false)
            }

            // Pin while still in progress
            db.setExcursionPinned(exc.id, true, ringStore)

            // Trip continues for several more slots after pinning, then closes via coalesce recovery
            for (ts in 1545L..1590L step 15L) {
                writeRingSample(ringStore, ts, 600 + (ts - 1500L).toInt())
                db.updateOngoingExcursionEnd(exc.id, ts, closeExcursion = false)
            }
            db.updateOngoingExcursionEnd(exc.id, 1590L, closeExcursion = true)
            db.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowSec = 1600L)

            // Rotate ring buffer completely past 1500..1590 (window = 960s)
            for (ts in 3000L..4100L step 15L) {
                writeRingSample(ringStore, ts, 500, knownPlaceId = 1)
            }
            assertTrue(ringStore.queryRange(0, 1500L, 1590L).isEmpty())

            val resolved = db.resolveSlotsForExcursion(exc.id, ringStore)
            assertEquals(
                listOf(1500L, 1515L, 1530L, 1545L, 1560L, 1575L, 1590L),
                resolved.map { it.bucketEpochSec }
            )
            assertEquals(690, resolved.last().co2PpmMean)
        } finally {
            ringStore.close()
            db.close()
            context.deleteDatabase(dbName)
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun testCoalesceMicroExcursionsRefreshesPinnedBlobAndProtectsCustomSlices() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "test_coalesce_${System.nanoTime()}.db"
        val tmpDir = Files.createTempDirectory("aql_coalesce").toFile()
        val db = MetadataDatabase(context, dbName)
        val ringStore = AqlRingBufferStore(File(tmpDir, "ring.aqlring"), 1L, compactSpecs())
        try {
            db.upsertMonitorDevice("EC:4D:3E:7D:79:BC", "CGDN1", "Monitor")

            // Part A: Sequential micro-excursions across 30s Wi-Fi flicker where first is pinned
            val e1 = db.startExcursion(1L, 1500L, "Part 1")
            for (ts in 1500L..1560L step 15L) {
                writeRingSample(ringStore, ts, 700 + (ts - 1500L).toInt())
            }
            db.updateOngoingExcursionEnd(e1.id, 1560L, closeExcursion = true, ringStore = ringStore)
            val e1Slice = db.getSlicesForExcursion(e1.id).single()
            db.updateSliceMetadata(e1Slice.id, "Hallway", "Custom label")
            db.setExcursionPinned(e1.id, true, ringStore)

            val e2 = db.startExcursion(1L, 1590L, "Part 2")
            for (ts in 1590L..1650L step 15L) {
                writeRingSample(ringStore, ts, 700 + (ts - 1500L).toInt())
            }
            db.updateOngoingExcursionEnd(e2.id, 1650L, closeExcursion = true, ringStore = ringStore)

            db.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowSec = 1700L)

            // Rotate ring buffer past 1650
            for (ts in 2700L..3800L step 15L) {
                writeRingSample(ringStore, ts, 500, knownPlaceId = 1)
            }
            assertTrue(ringStore.queryRange(0, 1500L, 1650L).isEmpty())

            val merged = db.getExcursions()
            assertEquals(1, merged.size)
            assertTrue(merged[0].isPinned)
            val slots = db.resolveSlotsForExcursion(merged[0].id, ringStore)
            assertEquals(
                listOf(1500L, 1515L, 1530L, 1545L, 1560L, 1590L, 1605L, 1620L, 1635L, 1650L),
                slots.map { it.bucketEpochSec }
            )

            // Part B: Carved multi-slice trip enclosing a simultaneous/overlapping custom-sliced trip
            for (ts in 4005L..4605L step 15L) {
                writeRingSample(ringStore, ts, 650)
            }
            val carved = db.startExcursion(1L, 4005L, "Carved 4005")
            db.updateOngoingExcursionEnd(carved.id, 4605L, closeExcursion = true)
            val carvedInit = db.getSlicesForExcursion(carved.id)
            assertTrue(db.splitSliceAt(carvedInit[0].id, 4305L))

            val overlap = db.startExcursion(1L, 4110L, "Overlap 4110")
            db.updateOngoingExcursionEnd(overlap.id, 4500L, closeExcursion = true)
            val ovInit = db.getSlicesForExcursion(overlap.id)
            assertTrue(db.splitSliceAt(ovInit[0].id, 4200L))

            db.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowSec = 4700L)

            val recentExcs = db.getExcursions().filter { it.startEpochSec >= 4000L }
            assertEquals(2, recentExcs.size)
            for (exc in recentExcs) {
                val slices = db.getSlicesForExcursion(exc.id)
                assertEquals(2, slices.size)
                for (s in slices) {
                    assertTrue(
                        "Inverted slice detected: ${s.startEpochSec} > ${s.endEpochSec}",
                        s.endEpochSec > s.startEpochSec
                    )
                }
            }
        } finally {
            ringStore.close()
            db.close()
            context.deleteDatabase(dbName)
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun testOutOfWindowPinnedSlicingTrimmingXlsxExportAndUnpinnedPruning() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "test_outofwindow_${System.nanoTime()}.db"
        val tmpDir = Files.createTempDirectory("aql_oow").toFile()
        val db = MetadataDatabase(context, dbName)
        val ringStore = AqlRingBufferStore(File(tmpDir, "ring.aqlring"), 1L, compactSpecs())
        try {
            val dev = db.upsertMonitorDevice("EC:4D:3E:7D:79:BC", "CGDN1", "Monitor")

            // Write 1500..1860 continuous slots
            for (ts in 1500L..1860L step 15L) {
                writeRingSample(ringStore, ts, 800 + (ts - 1500L).toInt())
            }

            // Trip 1 (Pinned): 1500..1590
            val trip1 = db.startExcursion(1L, 1500L, "Pinned Old Trip")
            db.updateOngoingExcursionEnd(trip1.id, 1590L, closeExcursion = true)
            db.setExcursionPinned(trip1.id, true, ringStore)

            // Trip 2 (Unpinned, rotated out of ring): 1650..1710 (gap from 1590 is 60s? Keep gap > 90s: 1710..1770)
            val trip2 = db.startExcursion(1L, 1710L, "Unpinned Rotated")
            db.updateOngoingExcursionEnd(trip2.id, 1770L, closeExcursion = true)

            // Trip 3 (Unpinned, still in ring slots if monitor turned off later): 1905..1965
            for (ts in 1905L..1965L step 15L) {
                writeRingSample(ringStore, ts, 900)
            }
            val trip3 = db.startExcursion(1L, 1905L, "Unpinned Monitor Off")
            db.updateOngoingExcursionEnd(trip3.id, 1965L, closeExcursion = true)

            // Rotate ring buffer up to 2700 (64 slots @ 15s = 960s -> oldest live slot = 1755)
            // Oops: make 1755 > 1770 -> rotate to 2850 -> oldest live slot = 1905 (so Trip 2 is empty in ring, Trip 3 is still in ring!)
            for (ts in 1980L..2850L step 15L) {
                writeRingSample(ringStore, ts, 500, knownPlaceId = 1)
            }
            assertTrue(ringStore.queryRange(0, 1500L, 1590L).isEmpty())
            assertTrue(ringStore.queryRange(0, 1710L, 1770L).isEmpty())
            assertFalse(ringStore.queryRange(0, 1905L, 1965L).isEmpty())

            // Simulate monitor off until nowSec = 3100 (3100 - 1965 = 1135s > 960s window)
            db.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowSec = 3100L)

            val remainingExcs = db.getExcursions()
            assertEquals(
                "Both expired/rotated unpinned trips should be pruned; only pinned Trip 1 remains",
                listOf(trip1.id),
                remainingExcs.map { it.id }
            )
            assertTrue(db.isExcursionOutsideRingWindow(remainingExcs[0], ringStore, nowEpochSec = 3100L))

            // Perform full slicing + divider move + trimming while Trip 1 is completely outside ring window
            val s0 = db.getSlicesForExcursion(trip1.id).single()
            assertTrue(db.splitSliceAt(s0.id, 1545L, ringStore))
            val splitSlices = db.getSlicesForExcursion(trip1.id)
            assertEquals(2, splitSlices.size)
            assertTrue(db.moveSharedDivider(splitSlices[0].id, splitSlices[1].id, 1560L, ringStore))

            assertTrue(db.trimExcursionStart(trip1.id, 1515L, ringStore))
            assertTrue(db.trimExcursionEnd(trip1.id, 1575L, ringStore))

            val trimmedExc = db.getExcursions().single()
            assertEquals(1515L, trimmedExc.startEpochSec)
            assertEquals(1575L, trimmedExc.endEpochSec)

            val trimmedSlices = db.getSlicesForExcursion(trip1.id)
            assertEquals(2, trimmedSlices.size)
            assertEquals(1515L, trimmedSlices[0].startEpochSec)
            assertEquals(1560L, trimmedSlices[0].endEpochSec)
            assertEquals(1560L, trimmedSlices[1].startEpochSec)
            assertEquals(1575L, trimmedSlices[1].endEpochSec)

            val resolvedSlots = db.resolveSlotsForExcursion(trip1.id, ringStore)
            assertEquals(listOf(1515L, 1530L, 1545L, 1560L, 1575L), resolvedSlots.map { it.bucketEpochSec })
            assertEquals(listOf(815, 830, 845, 860, 875), resolvedSlots.map { it.co2PpmMean })

            val xlsxBytes = XlsxExporter.exportSliceXlsx(dev, trimmedExc, trimmedSlices[0], resolvedSlots)
            val parsed = ByteArrayInputStream(xlsxBytes).use { XlsxImporter.parseXlsx(it) }
            val exportedEpochs = parsed.rows.map { it.slot.bucketEpochSec }
            assertEquals(listOf(1515L, 1530L, 1545L, 1560L), exportedEpochs)
            assertTrue(exportedEpochs.contains(1515L))
            assertTrue(exportedEpochs.contains(1560L))
            assertFalse(exportedEpochs.contains(1500L))
            assertFalse(exportedEpochs.contains(1575L))
        } finally {
            ringStore.close()
            db.close()
            context.deleteDatabase(dbName)
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun testKnownPlaceCacheInvalidationAndOpenExcursionCrashReconciliation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "test_cache_reconcile_${System.nanoTime()}.db"
        val tmpDir = Files.createTempDirectory("aql_cache_reconcile").toFile()
        val db = MetadataDatabase(context, dbName)
        val ringStore = AqlRingBufferStore(File(tmpDir, "ring.aqlring"), 1L, compactSpecs())
        try {
            // 1. Verify monitor_device cache consistency
            val dev1 = db.upsertMonitorDevice("EC:4D:3E:7D:79:BC", "CGDN1", "Monitor")
            val dev2 = db.upsertMonitorDevice("EC:4D:3E:7D:79:BC", "CGDN1", "Monitor")
            assertEquals(dev1.id, dev2.id)

            // 2. Verify known_place cache invalidation across create, link, and passive mesh BSSID learning
            assertTrue(db.getKnownPlaces().isEmpty())
            val home = db.createKnownPlaceWithWifi("Home", "HomeNet", "11:22:33:44:55:66")
            assertEquals(1, db.getKnownPlaces().size)
            assertEquals("HomeNet", db.getKnownPlaces().single().networks.single().ssid)

            // Duplicate BSSID should preserve the same network entry without dropping matchability
            db.linkWifiToKnownPlace(home.id, "HomeNet", "11:22:33:44:55:66")
            val placesAfterDup = db.getKnownPlaces()
            assertEquals(1, placesAfterDup.single().networks.size)

            // Passive mesh BSSID learning via matchKnownPlaceByWifi must invalidate cache
            val matchedByMesh = db.matchKnownPlaceByWifi("HomeNet", "aa:bb:cc:dd:ee:ff", placesAfterDup)
            assertEquals(home.id, matchedByMesh?.id)
            val updatedBssids = db.getKnownPlaces().single().networks.single().bssidListCsv
            assertTrue(updatedBssids.contains("11:22:33:44:55:66"))
            assertTrue(updatedBssids.contains("AA:BB:CC:DD:EE:FF"))
            assertEquals(home.id, db.matchKnownPlaceByWifi(null, "AA:BB:CC:DD:EE:FF")?.id)

            // 3. Verify open excursion crash reconciliation extends slice end from ringStore
            val exc = db.startExcursion(dev1.id, 1500L, "Open Trip Before Kill")
            for (ts in 1500L..1575L step 15L) {
                writeRingSample(ringStore, ts, 700 + (ts - 1500L).toInt(), knownPlaceId = 0)
            }
            // Simulate trailing stationary home sample after excursion slots; must not extend open slice past 1575
            writeRingSample(ringStore, 1590L, 520, knownPlaceId = home.id)

            // Before reconciliation, default initial slice ends at 1515
            assertEquals(1515L, db.getSlicesForExcursion(exc.id).single().endEpochSec)

            db.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowSec = 1600L)

            val reconciledExc = db.getExcursions().single { it.id == exc.id }
            assertEquals(null, reconciledExc.endEpochSec)
            val reconciledSlice = db.getSlicesForExcursion(exc.id).single()
            assertEquals(1575L, reconciledSlice.endEpochSec)
        } finally {
            ringStore.close()
            db.close()
            context.deleteDatabase(dbName)
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun testCompressedAql2PinnedStorageTrimSeekAndLegacyAqlpCompaction() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "test_aql2_storage_${System.nanoTime()}.db"
        val tmpDir = Files.createTempDirectory("aql_aql2").toFile()
        val db = MetadataDatabase(context, dbName)
        val ringStore = AqlRingBufferStore(File(tmpDir, "ring.aqlring"), 1L, compactSpecs())
        try {
            val dev = db.upsertMonitorDevice("EC:4D:3E:7D:79:BC", "CGDN1", "Monitor")

            // 1. Multi-chunk compressed pinned trip (2,400 slots = 10 hours = 3 chunks at 1,024 slots)
            val baseTs = (1_795_000_000L / 15L) * 15L
            val slots = List(2_400) { i ->
                AqlRingBufferStore.RingSlotRecord(
                    bucketEpochSec = baseTs + i * 15L,
                    sampleCount = 1 + (i % 8),
                    knownPlaceId = 0,
                    co2PpmMean = 600 + (i % 120),
                    co2PpmMin = 598 + (i % 120),
                    co2PpmMax = 603 + (i % 120),
                    pm25MeanX10 = 40 + (i % 15),
                    pm25Max = 4 + ((i % 15) / 10),
                    pm10MeanX10 = 50 + (i % 15),
                    pm10Max = 5 + ((i % 15) / 10),
                    tempCMeanX10 = 210 + (i / 300),
                    humidityMeanX10 = 430 + (i % 10),
                    batteryPctLast = (95 - (i / 300)).coerceAtLeast(20),
                    rssiDbmLast = -55 + (i % 7) - 3,
                    speedMpsX100 = if (i % 4 == 0) AqlRingBufferStore.SENTINEL_UINT16 else 140 + (i % 20),
                    gpsAccuracyMX10 = if (i % 4 == 0) AqlRingBufferStore.SENTINEL_UINT16 else 120
                )
            }
            // 1. Phase 1 (0.6.x read-ready): new pinned writes default to legacy AQLP and stay
            //    uncompacted during coalesce when ENABLE_AQL2_WRITES is false.
            assertFalse(PinnedSliceCodec.ENABLE_AQL2_WRITES)
            val startTs = slots.first().bucketEpochSec
            val endTs = slots.last().bucketEpochSec
            val importedId = db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = startTs,
                endEpochSec = endTs,
                title = "Phase 1 Legacy-Write Trip",
                notes = "",
                isPinned = true,
                slices = listOf(ImportedSliceSpec(startTs, endTs, "Full", "", true)),
                pinnedSlots = slots
            )

            val phase1Blob = db.readableDatabase.rawQuery(
                "SELECT raw_samples_payload FROM pinned_slice_data WHERE excursion_id = ?",
                arrayOf(importedId.toString())
            ).use { c ->
                assertTrue(c.moveToFirst())
                c.getBlob(0)
            }
            assertTrue(PinnedSliceCodec.isLegacyAqlpBlob(phase1Blob))
            assertEquals(slots.size, db.getPinnedSlotCountForExcursion(importedId))
            assertEquals(slots, db.getPinnedSlotsForExcursion(importedId))

            // Coalesce must leave AQLP untouched in Phase 1 (no premature AQL2 emission)
            db.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowSec = endTs + 3600L)
            val afterCoalesceBlob = db.readableDatabase.rawQuery(
                "SELECT raw_samples_payload FROM pinned_slice_data WHERE excursion_id = ?",
                arrayOf(importedId.toString())
            ).use { c ->
                assertTrue(c.moveToFirst())
                c.getBlob(0)
            }
            assertTrue(PinnedSliceCodec.isLegacyAqlpBlob(afterCoalesceBlob))

            // 2. Forward-compatibility: a 0.7.0 multi-chunk AQL2 blob restored onto 0.6.x is read,
            //    counted, range-queried, preserved through coalesce, and trimmed without data loss.
            val futureExcId = db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = startTs,
                endEpochSec = endTs,
                title = "Restored 0.7.0 AQL2 Trip",
                notes = "",
                isPinned = true,
                slices = listOf(ImportedSliceSpec(startTs, endTs, "Full", "", true)),
                pinnedSlots = null
            )
            val aql2Blob = PinnedSliceCodec.encode(slots)
            assertTrue(PinnedSliceCodec.isAql2Blob(aql2Blob))
            assertTrue(
                "Expected > 5x AQL2 compression ratio, got ${aql2Blob.size} B for ${slots.size * 32} B raw",
                aql2Blob.size * 5 < slots.size * AqlRingBufferStore.SLOT_SIZE_BYTES
            )
            db.writableDatabase.insert(
                "pinned_slice_data",
                null,
                ContentValues().apply {
                    put("excursion_id", futureExcId)
                    putNull("slice_id")
                    put("start_epoch_sec", startTs)
                    put("end_epoch_sec", endTs)
                    put("raw_samples_payload", aql2Blob)
                }
            )

            assertEquals(slots.size, db.getPinnedSlotCountForExcursion(futureExcId))
            assertEquals(slots, db.getPinnedSlotsForExcursion(futureExcId))

            // Coalesce must preserve the restored AQL2 trip intact (no silent truncation/emptying)
            db.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowSec = endTs + 3600L)
            assertEquals(slots.size, db.getPinnedSlotCountForExcursion(futureExcId))

            // Range query across chunk boundary (chunk 0 -> chunk 1)
            val rangeSlots = db.getPinnedSlotsForExcursionInRange(
                futureExcId,
                slots[950].bucketEpochSec,
                slots[1150].bucketEpochSec
            )
            assertEquals(slots.subList(950, 1151), rangeSlots)

            // Trim both ends of the restored AQL2 trip cleanly
            assertTrue(db.trimExcursionStart(futureExcId, slots[1100].bucketEpochSec, ringStore))
            assertTrue(db.trimExcursionEnd(futureExcId, slots[2100].bucketEpochSec, ringStore))
            assertEquals(1001, db.getPinnedSlotCountForExcursion(futureExcId))
            assertEquals(slots.subList(1100, 2101), db.getPinnedSlotsForExcursion(futureExcId))

            // 3. One-shot background compaction stays disabled by default in Phase 1, and when
            //    forced runs off-thread to upgrade legacy AQLP rows to compact AQL2 cleanly.
            assertFalse(db.startLegacyPinnedCompactionIfNeeded(force = false))
            val latch = CountDownLatch(1)
            val compactedAsync = AtomicInteger(-1)
            assertTrue(
                db.startLegacyPinnedCompactionIfNeeded(force = true) { count ->
                    compactedAsync.set(count)
                    latch.countDown()
                }
            )
            assertTrue("Timed out waiting for background compaction", latch.await(10, TimeUnit.SECONDS))
            assertTrue(compactedAsync.get() >= 1)
            // Once all legacy rows are compacted, subsequent calls must not spawn another thread
            assertFalse(db.startLegacyPinnedCompactionIfNeeded(force = true))

            val upgradedBlob = db.readableDatabase.rawQuery(
                "SELECT raw_samples_payload FROM pinned_slice_data WHERE excursion_id = ?",
                arrayOf(importedId.toString())
            ).use { c ->
                assertTrue(c.moveToFirst())
                c.getBlob(0)
            }
            assertTrue(PinnedSliceCodec.isAql2Blob(upgradedBlob))
            assertTrue(upgradedBlob.size * 5 < phase1Blob.size)
            assertEquals(slots.size, db.getPinnedSlotCountForExcursion(importedId))
            assertEquals(slots, db.getPinnedSlotsForExcursion(importedId))

            // 4. Optimistic concurrency guards: concurrent delete, unpin, or trim during off-thread
            //    compression must abort the stale compaction commit without resurrecting or clobbering data.
            val smallSlots = slots.subList(0, 120)
            val sStart = smallSlots.first().bucketEpochSec
            val sEnd = smallSlots.last().bucketEpochSec
            fun seedLegacyTrip(title: String): Long = db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = sStart,
                endEpochSec = sEnd,
                title = title,
                notes = "",
                isPinned = true,
                slices = listOf(ImportedSliceSpec(sStart, sEnd, "Seg", "", true)),
                pinnedSlots = smallSlots
            )

            // 4a. Concurrent delete -> compaction aborts, no resurrected pinned rows
            val delId = seedLegacyTrip("Race Delete")
            val delRes = db.compactSingleLegacyExcursionForTesting(delId) {
                db.deleteExcursion(delId)
            }
            assertEquals(-1, delRes)
            assertEquals(0, db.getPinnedSlotCountForExcursion(delId))
            assertTrue(db.getExcursions().none { it.id == delId })

            // 4b. Concurrent unpin -> compaction aborts, pinned rows remain deleted
            val unpinId = seedLegacyTrip("Race Unpin")
            val unpinRes = db.compactSingleLegacyExcursionForTesting(unpinId) {
                db.setExcursionPinned(unpinId, false)
            }
            assertEquals(-1, unpinRes)
            assertEquals(0, db.getPinnedSlotCountForExcursion(unpinId))
            assertFalse(db.getExcursions().single { it.id == unpinId }.isPinned)

            // 4c. Concurrent trim -> compaction aborts, trimmed range stays intact
            val trimId = seedLegacyTrip("Race Trim")
            val trimStartSec = smallSlots[40].bucketEpochSec
            val trimRes = db.compactSingleLegacyExcursionForTesting(trimId) {
                assertTrue(db.trimExcursionStart(trimId, trimStartSec, ringStore))
            }
            assertEquals(-1, trimRes)
            assertEquals(80, db.getPinnedSlotCountForExcursion(trimId))
            assertEquals(smallSlots.subList(40, 120), db.getPinnedSlotsForExcursion(trimId))
        } finally {
            ringStore.close()
            db.close()
            context.deleteDatabase(dbName)
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun testAql2ReviewSafetyGuardsLargeTrimRollbackIsolationAndSnapshots() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "test_aql2_guards_${System.nanoTime()}.db"
        val tmpDir = Files.createTempDirectory("aql_aql2_guards").toFile()
        val db = MetadataDatabase(context, dbName)
        val ringStore = AqlRingBufferStore(File(tmpDir, "ring.aqlring"), 1L, compactSpecs())
        try {
            val dev = db.upsertMonitorDevice("EC:4D:3E:7D:79:BC", "CGDN1", "Monitor")
            val baseTs = (1_795_000_000L / 15L) * 15L

            fun makeSlot(ts: Long, co2: Int): AqlRingBufferStore.RingSlotRecord =
                AqlRingBufferStore.RingSlotRecord(
                    bucketEpochSec = ts,
                    sampleCount = 3,
                    knownPlaceId = 0,
                    co2PpmMean = co2,
                    co2PpmMin = co2 - 2,
                    co2PpmMax = co2 + 2,
                    pm25MeanX10 = 40,
                    pm25Max = 4,
                    pm10MeanX10 = 50,
                    pm10Max = 5,
                    tempCMeanX10 = 215,
                    humidityMeanX10 = 440,
                    batteryPctLast = 90,
                    rssiDbmLast = -55,
                    speedMpsX100 = 140,
                    gpsAccuracyMX10 = 100
                )

            // Finding #9: Verify PRAGMA auto_vacuum on Android SQLite (stock Android uses FULL = 1)
            val autoVacuumMode = db.readableDatabase.rawQuery("PRAGMA auto_vacuum", null).use { c ->
                assertTrue(c.moveToFirst())
                c.getInt(0)
            }
            assertEquals("Expected Android SQLite FULL auto_vacuum (1)", 1, autoVacuumMode)

            // Finding #10: Duplicate timestamps on import are deduplicated (last-write-wins) before encoding
            val dupSlots = listOf(
                makeSlot(baseTs, 500),
                makeSlot(baseTs + 15L, 600),
                makeSlot(baseTs + 15L, 650),
                makeSlot(baseTs + 30L, 700)
            )
            val dupExcId = db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = baseTs,
                endEpochSec = baseTs + 30L,
                title = "Dup Import",
                notes = "",
                isPinned = true,
                slices = listOf(ImportedSliceSpec(baseTs, baseTs + 30L, "All", "", true)),
                pinnedSlots = dupSlots
            )
            assertEquals(3, db.getPinnedSlotCountForExcursion(dupExcId))
            val dupDecoded = db.getPinnedSlotsForExcursion(dupExcId)!!
            assertEquals(listOf(500, 650, 700), dupDecoded.map { it.co2PpmMean })

            // Finding #1: Trimming a 75,000-slot (~13-day) single-row AQL2 trip in Phase 1 splits into
            // multiple AQLP rows each <= DEFAULT_MAX_ROW_PAYLOAD_BYTES and reads back cleanly
            val bigSlots = List(75_000) { i -> makeSlot(baseTs + 10_000L * 15L + i * 15L, 550 + (i % 60)) }
            val bigStart = bigSlots.first().bucketEpochSec
            val bigEnd = bigSlots.last().bucketEpochSec
            val bigAql2 = PinnedSliceCodec.encode(bigSlots)
            assertTrue(bigAql2.size < PinnedSliceCodec.DEFAULT_MAX_ROW_PAYLOAD_BYTES)
            val bigExcId = db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = bigStart,
                endEpochSec = bigEnd,
                title = "13-Day AQL2 Trip",
                notes = "",
                isPinned = true,
                slices = listOf(ImportedSliceSpec(bigStart, bigEnd, "Long", "", true)),
                pinnedSlots = null
            )
            db.writableDatabase.insertOrThrow(
                "pinned_slice_data",
                null,
                ContentValues().apply {
                    put("excursion_id", bigExcId)
                    putNull("slice_id")
                    put("start_epoch_sec", bigStart)
                    put("end_epoch_sec", bigEnd)
                    put("raw_samples_payload", bigAql2)
                }
            )
            val bigTrimStart = bigSlots[20].bucketEpochSec
            assertEquals(
                TrimExcursionResult.TRIMMED,
                db.trimExcursionStartWithResult(bigExcId, bigTrimStart, ringStore)
            )
            val rowSizes = ArrayList<Int>()
            db.readableDatabase.rawQuery(
                "SELECT length(raw_samples_payload) FROM pinned_slice_data WHERE excursion_id = ?",
                arrayOf(bigExcId.toString())
            ).use { c ->
                while (c.moveToNext()) rowSizes.add(c.getInt(0))
            }
            assertTrue("Expected >= 4 split AQLP rows, got ${rowSizes.size}", rowSizes.size >= 4)
            assertTrue(rowSizes.all { it <= PinnedSliceCodec.DEFAULT_MAX_ROW_PAYLOAD_BYTES })
            assertEquals(74_980, db.getPinnedSlotCountForExcursion(bigExcId))
            val bigReadBack = db.getPinnedSlotsForExcursion(bigExcId)!!
            assertEquals(74_980, bigReadBack.size)
            assertEquals(bigSlots[20], bigReadBack.first())
            assertEquals(bigSlots.last(), bigReadBack.last())
            db.deleteExcursion(bigExcId)

            // Findings #2, #3, #12: Unsupported AQL2 v2, unsupported codec 99, and corrupt chunk
            val uSlots = List(1_500) { i -> makeSlot(baseTs + 1_000_000L * 15L + i * 15L, 600 + (i % 50)) }
            val uStart = uSlots.first().bucketEpochSec
            val uEnd = uSlots.last().bucketEpochSec
            val validAql2 = PinnedSliceCodec.encode(uSlots, chunkMaxSlots = 1024)
            val futureVersionBlob = validAql2.copyOf().also { it[4] = 2.toByte() }
            val futureCodecBlob = validAql2.copyOf().also { it[5] = 99.toByte() }
            val corruptChunk0Blob = validAql2.copyOf().also {
                val c0 = PinnedSliceCodec.HEADER_SIZE_BYTES + 2 * PinnedSliceCodec.CHUNK_INDEX_ENTRY_BYTES
                for (k in c0 until c0 + 16) it[k] = (it[k].toInt() xor 0x5A).toByte()
            }

            fun insertPinnedRaw(title: String, blob: ByteArray): Long {
                val id = db.createImportedExcursion(
                    deviceId = dev.id,
                    startEpochSec = uStart,
                    endEpochSec = uEnd,
                    title = title,
                    notes = "",
                    isPinned = true,
                    slices = listOf(ImportedSliceSpec(uStart, uEnd, "Seg", "", true)),
                    pinnedSlots = null
                )
                db.writableDatabase.insertOrThrow(
                    "pinned_slice_data",
                    null,
                    ContentValues().apply {
                        put("excursion_id", id)
                        putNull("slice_id")
                        put("start_epoch_sec", uStart)
                        put("end_epoch_sec", uEnd)
                        put("raw_samples_payload", blob)
                    }
                )
                return id
            }

            fun readSingleBlob(excId: Long): ByteArray = db.readableDatabase.rawQuery(
                "SELECT raw_samples_payload FROM pinned_slice_data WHERE excursion_id = ?",
                arrayOf(excId.toString())
            ).use { c ->
                assertTrue(c.moveToFirst())
                c.getBlob(0)
            }

            // Test with EMPTY ring first, then with OVERLAPPING ring slots
            val testPayloads = listOf(
                "Future v2" to futureVersionBlob,
                "Future codec" to futureCodecBlob,
                "Corrupt chunk0" to corruptChunk0Blob
            )
            for ((label, payload) in testPayloads) {
                val id = insertPinnedRaw("$label (empty ring)", payload)
                assertEquals(
                    TrimExcursionResult.UNREADABLE_PINNED_DATA,
                    db.trimExcursionStartWithResult(id, uSlots[100].bucketEpochSec, ringStore)
                )
                val excAfter = db.getExcursions().single { it.id == id }
                assertEquals(uStart, excAfter.startEpochSec)
                assertEquals(uEnd, excAfter.endEpochSec)
                assertEquals(uStart, db.getSlicesForExcursion(id).single().startEpochSec)
                assertArrayEquals(payload, readSingleBlob(id))
                db.deleteExcursion(id)
            }

            // Now populate ring with overlapping tail slots
            for (k in (uSlots.size - 10) until uSlots.size) {
                writeRingSample(ringStore, uSlots[k].bucketEpochSec, uSlots[k].co2PpmMean)
            }
            val v2WithRingId = insertPinnedRaw("Future v2 (with ring)", futureVersionBlob)
            val corruptWithRingId = insertPinnedRaw("Corrupt chunk0 (with ring)", corruptChunk0Blob)

            // Finding #12: Recent unreadable trip must report outside-ring so unpin warns the user
            val v2Exc = db.getExcursions().single { it.id == v2WithRingId }
            assertTrue(db.isExcursionOutsideRingWindow(v2Exc, ringStore, nowEpochSec = uEnd + 30L))

            // Finding #3: Coalesce and setExcursionPinned must preserve unreadable payloads untouched
            db.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowSec = uEnd + 30L)
            assertArrayEquals(futureVersionBlob, readSingleBlob(v2WithRingId))
            assertArrayEquals(corruptChunk0Blob, readSingleBlob(corruptWithRingId))
            assertTrue(db.setExcursionPinned(v2WithRingId, true, ringStore))
            assertArrayEquals(futureVersionBlob, readSingleBlob(v2WithRingId))

            // Finding #2 with overlapping ring: trim must still report UNREADABLE and preserve bytes/bounds
            assertEquals(
                TrimExcursionResult.UNREADABLE_PINNED_DATA,
                db.trimExcursionStartWithResult(v2WithRingId, uSlots[100].bucketEpochSec, ringStore)
            )
            assertEquals(uStart, db.getExcursions().single { it.id == v2WithRingId }.startEpochSec)
            assertArrayEquals(futureVersionBlob, readSingleBlob(v2WithRingId))
            assertEquals(
                TrimExcursionResult.UNREADABLE_PINNED_DATA,
                db.trimExcursionStartWithResult(corruptWithRingId, uSlots[100].bucketEpochSec, ringStore)
            )
            assertArrayEquals(corruptChunk0Blob, readSingleBlob(corruptWithRingId))

            // Finding #3 (mixed rows in compaction): legacy AQLP + unreadable AQL2 v2 row must be skipped
            val mixedId = insertPinnedRaw("Mixed Legacy+V2", PinnedSliceCodec.encodeLegacyAqlp(uSlots.subList(0, 20)))
            db.writableDatabase.insertOrThrow(
                "pinned_slice_data",
                null,
                ContentValues().apply {
                    put("excursion_id", mixedId)
                    putNull("slice_id")
                    put("start_epoch_sec", uStart)
                    put("end_epoch_sec", uEnd)
                    put("raw_samples_payload", futureVersionBlob)
                }
            )
            assertEquals(-2, db.compactSingleLegacyExcursionForTesting(mixedId))
            val mixedRowCount = db.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM pinned_slice_data WHERE excursion_id = ?",
                arrayOf(mixedId.toString())
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            assertEquals(2, mixedRowCount)

            // Finding #3 control: a valid empty (0-slot) blob IS still refreshed from the ring on coalesce
            val emptyPinId = insertPinnedRaw("Valid Empty Pin", PinnedSliceCodec.encodeLegacyAqlp(emptyList()))
            db.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowSec = uEnd + 30L)
            assertEquals(10, db.getPinnedSlotCountForExcursion(emptyPinId))

            // Finding #6: insertOrThrow rolls back delete if insert fails (original rows survive intact)
            val rollbackId = insertPinnedRaw("Rollback Guard", PinnedSliceCodec.encodeLegacyAqlp(uSlots.subList(0, 15)))
            db.writableDatabase.execSQL(
                """
                CREATE TEMP TRIGGER fail_pin_insert
                BEFORE INSERT ON pinned_slice_data
                WHEN NEW.excursion_id = $rollbackId
                BEGIN
                    SELECT RAISE(ABORT, 'simulated_disk_full');
                END;
                """.trimIndent()
            )
            try {
                assertFalse(db.setExcursionPinned(rollbackId, true, ringStore))
                assertEquals(15, db.getPinnedSlotCountForExcursion(rollbackId))
            } finally {
                db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_pin_insert")
            }

            // Finding #7: One failing trip + orphaned legacy row must not block good trip compaction
            // and must not re-spawn another worker on subsequent startLegacyPinnedCompactionIfNeeded
            val badCompId = insertPinnedRaw("Bad Compaction Trip", PinnedSliceCodec.encodeLegacyAqlp(uSlots.subList(0, 30)))
            val goodCompId = insertPinnedRaw("Good Compaction Trip", PinnedSliceCodec.encodeLegacyAqlp(uSlots.subList(0, 40)))
            // Also insert an orphaned legacy AQLP row whose excursion does not exist
            db.writableDatabase.insertOrThrow(
                "pinned_slice_data",
                null,
                ContentValues().apply {
                    put("excursion_id", 999_999L)
                    putNull("slice_id")
                    put("start_epoch_sec", uStart)
                    put("end_epoch_sec", uEnd)
                    put("raw_samples_payload", PinnedSliceCodec.encodeLegacyAqlp(uSlots.subList(0, 10)))
                }
            )
            db.writableDatabase.execSQL(
                """
                CREATE TEMP TRIGGER fail_bad_comp
                BEFORE INSERT ON pinned_slice_data
                WHEN NEW.excursion_id = $badCompId
                BEGIN
                    SELECT RAISE(ABORT, 'simulated_compaction_fail');
                END;
                """.trimIndent()
            )
            try {
                val compactedCount = db.compactLegacyPinnedBlobs(reclaimSpace = false)
                assertTrue("Expected good trip to compact despite bad trip", compactedCount >= 1)
                assertTrue(PinnedSliceCodec.isAql2Blob(readSingleBlob(goodCompId)))
                assertTrue(PinnedSliceCodec.isLegacyAqlpBlob(readSingleBlob(badCompId)))
                // Next call must NOT start another worker (bad, mixed, and orphan are excluded/skipped)
                assertFalse(db.startLegacyPinnedCompactionIfNeeded(force = true))
            } finally {
                db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_bad_comp")
            }

            // Addendum A: Nested pinned reads (full & range) inside an outer caller transaction
            // must mark their child transaction successful so outer writes are never silently rolled back.
            val nestedSlots = List(10) { i -> makeSlot(baseTs + 1_500_000L * 15L + i * 15L, 610 + i) }
            val nestedId = db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = nestedSlots.first().bucketEpochSec,
                endEpochSec = nestedSlots.last().bucketEpochSec,
                title = "Initial Nested Title",
                notes = "",
                isPinned = true,
                slices = listOf(
                    ImportedSliceSpec(
                        nestedSlots.first().bucketEpochSec,
                        nestedSlots.last().bucketEpochSec,
                        "Seg",
                        "",
                        true
                    )
                ),
                pinnedSlots = nestedSlots
            )
            db.writableDatabase.beginTransaction()
            try {
                db.writableDatabase.update(
                    "excursion",
                    ContentValues().apply { put("title", "Updated After Full Read") },
                    "id = ?",
                    arrayOf(nestedId.toString())
                )
                assertEquals(nestedSlots, db.getPinnedSlotsForExcursion(nestedId))
                db.writableDatabase.setTransactionSuccessful()
            } finally {
                db.writableDatabase.endTransaction()
            }
            assertEquals("Updated After Full Read", db.getExcursions().single { it.id == nestedId }.title)

            db.writableDatabase.beginTransaction()
            try {
                db.writableDatabase.update(
                    "excursion",
                    ContentValues().apply { put("title", "Updated After Range Read") },
                    "id = ?",
                    arrayOf(nestedId.toString())
                )
                assertEquals(
                    nestedSlots.subList(2, 6),
                    db.getPinnedSlotsForExcursionInRange(
                        nestedId,
                        nestedSlots[2].bucketEpochSec,
                        nestedSlots[5].bucketEpochSec
                    )
                )
                db.writableDatabase.setTransactionSuccessful()
            } finally {
                db.writableDatabase.endTransaction()
            }
            assertEquals("Updated After Range Read", db.getExcursions().single { it.id == nestedId }.title)

            // Finding #8 (Addendum B): Transactional multi-row read across > 2 MB of rows (forcing
            // CursorWindow refill) survives concurrent compaction without crashing.
            val largeRaceSlots = List(75_000) { i -> makeSlot(baseTs + 2_000_000L * 15L + i * 15L, 700 + (i % 30)) }
            val multiRowId = db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = largeRaceSlots.first().bucketEpochSec,
                endEpochSec = largeRaceSlots.last().bucketEpochSec,
                title = "Large Multi-Window Snapshot Trip",
                notes = "",
                isPinned = true,
                slices = listOf(
                    ImportedSliceSpec(
                        largeRaceSlots.first().bucketEpochSec,
                        largeRaceSlots.last().bucketEpochSec,
                        "Seg",
                        "",
                        true
                    )
                ),
                pinnedSlots = null
            )
            for (sub in largeRaceSlots.chunked(16_000)) {
                db.writableDatabase.insertOrThrow(
                    "pinned_slice_data",
                    null,
                    ContentValues().apply {
                        put("excursion_id", multiRowId)
                        putNull("slice_id")
                        put("start_epoch_sec", sub.first().bucketEpochSec)
                        put("end_epoch_sec", sub.last().bucketEpochSec)
                        put("raw_samples_payload", PinnedSliceCodec.encodeLegacyAqlp(sub))
                    }
                )
            }
            val compactionDone = CountDownLatch(1)
            val compactionStarted = AtomicInteger(0)
            db.onPinnedReadRowHookForTesting = { rowIdx ->
                if (rowIdx == 1 && compactionStarted.compareAndSet(0, 1)) {
                    Thread {
                        try {
                            db.compactSingleLegacyExcursionForTesting(multiRowId)
                        } finally {
                            compactionDone.countDown()
                        }
                    }.start()
                    // Hold briefly so compaction races directly against the cursor-window refill
                    compactionDone.await(3, TimeUnit.SECONDS)
                }
            }
            try {
                val readSlots = db.getPinnedSlotsForExcursion(multiRowId)!!
                assertEquals(largeRaceSlots.size, readSlots.size)
                assertEquals(largeRaceSlots.first(), readSlots.first())
                assertEquals(largeRaceSlots.last(), readSlots.last())
            } finally {
                db.onPinnedReadRowHookForTesting = null
            }
            assertTrue("Timed out waiting for concurrent compaction", compactionDone.await(20, TimeUnit.SECONDS))
            assertTrue(PinnedSliceCodec.isAql2Blob(readSingleBlob(multiRowId)))
            assertEquals(largeRaceSlots.size, db.getPinnedSlotCountForExcursion(multiRowId))
        } finally {
            ringStore.close()
            db.close()
            context.deleteDatabase(dbName)
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun testCoalesceMergePreservesSecondTripsPinnedAndUnreadablePayloads() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "test_merge_pinned_${System.nanoTime()}.db"
        val tmpDir = Files.createTempDirectory("aql_merge_pinned").toFile()
        val db = MetadataDatabase(context, dbName)
        val ringStore = AqlRingBufferStore(File(tmpDir, "ring.aqlring"), 1L, compactSpecs())
        try {
            val dev = db.upsertMonitorDevice("EC:4D:3E:7D:79:BC", "CGDN1", "Monitor")
            val baseTs = (1_790_000_000L / 15L) * 15L // far outside empty ring

            fun makeSlot(ts: Long, co2: Int): AqlRingBufferStore.RingSlotRecord =
                AqlRingBufferStore.RingSlotRecord(
                    bucketEpochSec = ts,
                    sampleCount = 2,
                    knownPlaceId = 0,
                    co2PpmMean = co2,
                    co2PpmMin = co2,
                    co2PpmMax = co2,
                    pm25MeanX10 = 30,
                    pm25Max = 3,
                    pm10MeanX10 = 40,
                    pm10Max = 4,
                    tempCMeanX10 = 210,
                    humidityMeanX10 = 450,
                    batteryPctLast = 88,
                    rssiDbmLast = -58,
                    speedMpsX100 = 120,
                    gpsAccuracyMX10 = 90
                )

            // 1. Adjacent pinned trips (60s apart, empty ring): merge must keep BOTH trips' samples
            val trip1Slots = List(10) { i -> makeSlot(baseTs + i * 15L, 600 + i) }
            val trip2Start = trip1Slots.last().bucketEpochSec + 60L
            val trip2Slots = List(10) { i -> makeSlot(trip2Start + i * 15L, 800 + i) }

            val adj1 = db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = trip1Slots.first().bucketEpochSec,
                endEpochSec = trip1Slots.last().bucketEpochSec,
                title = "Imported Leg 1",
                notes = "",
                isPinned = true,
                slices = listOf(ImportedSliceSpec(trip1Slots.first().bucketEpochSec, trip1Slots.last().bucketEpochSec, "Leg 1", "", true)),
                pinnedSlots = trip1Slots
            )
            db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = trip2Slots.first().bucketEpochSec,
                endEpochSec = trip2Slots.last().bucketEpochSec,
                title = "Imported Leg 2",
                notes = "",
                isPinned = true,
                slices = listOf(ImportedSliceSpec(trip2Slots.first().bucketEpochSec, trip2Slots.last().bucketEpochSec, "Leg 2", "", true)),
                pinnedSlots = trip2Slots
            )

            db.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowSec = trip2Slots.last().bucketEpochSec + 86_400L * 20L)

            val afterAdj = db.getExcursions()
            assertEquals(1, afterAdj.size)
            assertEquals(adj1, afterAdj.single().id)
            assertTrue(afterAdj.single().isPinned)
            assertEquals(trip1Slots + trip2Slots, db.getPinnedSlotsForExcursion(adj1))
            db.deleteExcursion(adj1)

            // 2. Pinned trip contained inside an unpinned trip (empty ring): outer becomes pinned and
            //    retains the inner trip's pinned samples
            val outerStart = baseTs + 10_000L * 15L
            val outerEnd = outerStart + 600L
            val innerSlots = List(8) { i -> makeSlot(outerStart + 120L + i * 15L, 900 + i) }
            val outerExc = db.startExcursion(dev.id, outerStart, "Unpinned Outer", isManual = true)
            db.updateOngoingExcursionEnd(outerExc.id, outerEnd, closeExcursion = true)
            db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = innerSlots.first().bucketEpochSec,
                endEpochSec = innerSlots.last().bucketEpochSec,
                title = "Pinned Inner",
                notes = "",
                isPinned = true,
                slices = listOf(
                    ImportedSliceSpec(
                        innerSlots.first().bucketEpochSec,
                        innerSlots.last().bucketEpochSec,
                        MetadataDatabase.DEFAULT_SLICE_LABEL,
                        "",
                        true
                    )
                ),
                pinnedSlots = innerSlots
            )

            db.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowSec = outerEnd + 86_400L * 20L)

            val afterContained = db.getExcursions()
            assertEquals(1, afterContained.size)
            assertEquals(outerExc.id, afterContained.single().id)
            assertTrue(afterContained.single().isPinned)
            assertEquals(innerSlots, db.getPinnedSlotsForExcursion(outerExc.id))
            db.deleteExcursion(outerExc.id)

            // 3. Adjacent merge where the second trip has an unreadable AQL2 v2 blob: re-parenting
            //    preserves the exact unreadable payload on the surviving trip
            val uStart1 = baseTs + 20_000L * 15L
            val uSlots1 = List(6) { i -> makeSlot(uStart1 + i * 15L, 620 + i) }
            val uStart2 = uSlots1.last().bucketEpochSec + 45L
            val uSlots2 = List(6) { i -> makeSlot(uStart2 + i * 15L, 720 + i) }
            val v2Payload = PinnedSliceCodec.encode(uSlots2).also { it[4] = 2.toByte() }

            val keepId = db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = uSlots1.first().bucketEpochSec,
                endEpochSec = uSlots1.last().bucketEpochSec,
                title = "Readable First",
                notes = "",
                isPinned = true,
                slices = listOf(ImportedSliceSpec(uSlots1.first().bucketEpochSec, uSlots1.last().bucketEpochSec, "A", "", true)),
                pinnedSlots = uSlots1
            )
            val secondId = db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = uSlots2.first().bucketEpochSec,
                endEpochSec = uSlots2.last().bucketEpochSec,
                title = "Future V2 Second",
                notes = "",
                isPinned = true,
                slices = listOf(ImportedSliceSpec(uSlots2.first().bucketEpochSec, uSlots2.last().bucketEpochSec, "B", "", true)),
                pinnedSlots = null
            )
            db.writableDatabase.insertOrThrow(
                "pinned_slice_data",
                null,
                ContentValues().apply {
                    put("excursion_id", secondId)
                    putNull("slice_id")
                    put("start_epoch_sec", uSlots2.first().bucketEpochSec)
                    put("end_epoch_sec", uSlots2.last().bucketEpochSec)
                    put("raw_samples_payload", v2Payload)
                }
            )

            db.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowSec = uSlots2.last().bucketEpochSec + 86_400L * 20L)

            assertEquals(listOf(keepId), db.getExcursions().map { it.id })
            val blobsAfterMerge = ArrayList<ByteArray>()
            db.readableDatabase.rawQuery(
                "SELECT raw_samples_payload FROM pinned_slice_data WHERE excursion_id = ? ORDER BY id ASC",
                arrayOf(keepId.toString())
            ).use { c ->
                while (c.moveToNext()) blobsAfterMerge.add(c.getBlob(0))
            }
            assertEquals(2, blobsAfterMerge.size)
            assertArrayEquals(v2Payload, blobsAfterMerge[1])
            assertEquals(uSlots1, db.getPinnedSlotsForExcursion(keepId))
            db.deleteExcursion(keepId)

            // 4. Failed merge write (simulated SQLite error) must not escape coalesce, must roll back
            //    cleanly leaving both trips intact, and must not corrupt current loop state.
            val failStart1 = baseTs + 30_000L * 15L
            val failSlots1 = List(6) { i -> makeSlot(failStart1 + i * 15L, 640 + i) }
            val failStart2 = failSlots1.last().bucketEpochSec + 45L
            val failSlots2 = List(6) { i -> makeSlot(failStart2 + i * 15L, 740 + i) }
            val failId1 = db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = failSlots1.first().bucketEpochSec,
                endEpochSec = failSlots1.last().bucketEpochSec,
                title = "Fail Merge 1",
                notes = "",
                isPinned = true,
                slices = listOf(ImportedSliceSpec(failSlots1.first().bucketEpochSec, failSlots1.last().bucketEpochSec, "A", "", true)),
                pinnedSlots = failSlots1
            )
            val failId2 = db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = failSlots2.first().bucketEpochSec,
                endEpochSec = failSlots2.last().bucketEpochSec,
                title = "Fail Merge 2",
                notes = "",
                isPinned = true,
                slices = listOf(ImportedSliceSpec(failSlots2.first().bucketEpochSec, failSlots2.last().bucketEpochSec, "B", "", true)),
                pinnedSlots = failSlots2
            )
            val failOuterStart = baseTs + 40_000L * 15L
            val failOuterEnd = failOuterStart + 600L
            val failOuter = db.startExcursion(dev.id, failOuterStart, "Fail Contained Outer", isManual = true)
            db.updateOngoingExcursionEnd(failOuter.id, failOuterEnd, closeExcursion = true)
            val failInnerSlots = List(6) { i -> makeSlot(failOuterStart + 120L + i * 15L, 840 + i) }
            val failInnerId = db.createImportedExcursion(
                deviceId = dev.id,
                startEpochSec = failInnerSlots.first().bucketEpochSec,
                endEpochSec = failInnerSlots.last().bucketEpochSec,
                title = "Fail Contained Inner",
                notes = "",
                isPinned = true,
                slices = listOf(
                    ImportedSliceSpec(
                        failInnerSlots.first().bucketEpochSec,
                        failInnerSlots.last().bucketEpochSec,
                        MetadataDatabase.DEFAULT_SLICE_LABEL,
                        "",
                        true
                    )
                ),
                pinnedSlots = failInnerSlots
            )
            db.writableDatabase.execSQL(
                """
                CREATE TEMP TRIGGER fail_merge_reparent
                BEFORE UPDATE ON pinned_slice_data
                BEGIN
                    SELECT RAISE(ABORT, 'simulated_disk_full_merge');
                END;
                """.trimIndent()
            )
            try {
                // Must NOT throw into caller (AqlCollectorService.onCreate)
                db.coalesceMicroExcursionsAndRestoreRingPlaceIds(
                    ringStore,
                    nowSec = failOuterEnd + 86_400L * 20L
                )
            } finally {
                db.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_merge_reparent")
            }
            // Adjacent pair rolled back cleanly with both trips and samples intact
            val remainingIds = db.getExcursions().map { it.id }.toSet()
            assertTrue(remainingIds.contains(failId1))
            assertTrue(remainingIds.contains(failId2))
            assertEquals(failSlots1, db.getPinnedSlotsForExcursion(failId1))
            assertEquals(failSlots2, db.getPinnedSlotsForExcursion(failId2))
            // Contained pair rolled back cleanly with inner pinned samples intact
            assertTrue(remainingIds.contains(failInnerId))
            assertEquals(failInnerSlots, db.getPinnedSlotsForExcursion(failInnerId))
        } finally {
            ringStore.close()
            db.close()
            context.deleteDatabase(dbName)
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun testOversizedPreSplitLegacyAqlpRowOver2MbReadsCoalescesTrimsAndCompactsSafely() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "test_oversized_aqlp_${System.nanoTime()}.db"
        val tmpDir = Files.createTempDirectory("aql_oversized_aqlp").toFile()
        val db = MetadataDatabase(context, dbName)
        val ringStore = AqlRingBufferStore(File(tmpDir, "ring.aqlring"), 1L, compactSpecs())
        try {
            val dev = db.upsertMonitorDevice("EC:4D:3E:7D:79:BC", "CGDN1", "Monitor")
            val baseTs = (1_795_000_000L / 15L) * 15L
            val slotCount = 75_000 // ~2.40 MB single legacy AQLP row (> 2 MB Android CursorWindow ceiling)
            val slots = List(slotCount) { i ->
                AqlRingBufferStore.RingSlotRecord(
                    bucketEpochSec = baseTs + i * 15L,
                    sampleCount = 2,
                    knownPlaceId = 0,
                    co2PpmMean = 580 + (i % 100),
                    co2PpmMin = 578 + (i % 100),
                    co2PpmMax = 582 + (i % 100),
                    pm25MeanX10 = 35,
                    pm25Max = 4,
                    pm10MeanX10 = 45,
                    pm10Max = 5,
                    tempCMeanX10 = 212,
                    humidityMeanX10 = 435,
                    batteryPctLast = 86,
                    rssiDbmLast = -57,
                    speedMpsX100 = 130,
                    gpsAccuracyMX10 = 95
                )
            }
            val startTs = slots.first().bucketEpochSec
            val endTs = slots.last().bucketEpochSec
            val oversizedAqlp = PinnedSliceCodec.encodeLegacyAqlp(slots)
            assertTrue("Expected > 2 MB single AQLP blob, got ${oversizedAqlp.size}", oversizedAqlp.size > 2 * 1024 * 1024)

            fun insertOversizedTrip(title: String, excursionEndTs: Long = endTs): Long {
                val excId = db.createImportedExcursion(
                    deviceId = dev.id,
                    startEpochSec = startTs,
                    endEpochSec = excursionEndTs,
                    title = title,
                    notes = "",
                    isPinned = true,
                    slices = listOf(ImportedSliceSpec(startTs, excursionEndTs, "Full", "", true)),
                    pinnedSlots = null
                )
                db.writableDatabase.insertOrThrow(
                    "pinned_slice_data",
                    null,
                    ContentValues().apply {
                        put("excursion_id", excId)
                        putNull("slice_id")
                        put("start_epoch_sec", startTs)
                        put("end_epoch_sec", endTs)
                        put("raw_samples_payload", oversizedAqlp)
                    }
                )
                return excId
            }

            fun readRowSizes(excId: Long): List<Int> {
                val sizes = ArrayList<Int>()
                db.readableDatabase.rawQuery(
                    "SELECT length(raw_samples_payload) FROM pinned_slice_data WHERE excursion_id = ? ORDER BY id ASC",
                    arrayOf(excId.toString())
                ).use { c ->
                    while (c.moveToNext()) sizes.add(c.getInt(0))
                }
                return sizes
            }

            // 1. Direct read, range read, and in-place trim on a 2.4 MB single-row legacy AQLP trip
            val tripId = insertOversizedTrip("Legacy 2.4MB Direct & In-Place Trim")
            assertEquals(slotCount, db.getPinnedSlotCountForExcursion(tripId))

            val fullRead = db.getPinnedSlotsForExcursion(tripId)!!
            assertEquals(slotCount, fullRead.size)
            assertEquals(slots.first(), fullRead.first())
            assertEquals(slots.last(), fullRead.last())

            val rangeRead = db.getPinnedSlotsForExcursionInRange(
                tripId,
                slots[10_000].bucketEpochSec,
                slots[10_099].bucketEpochSec
            )
            assertEquals(slots.subList(10_000, 10_100), rangeRead)

            val trimmedStartTs = slots[50].bucketEpochSec
            assertEquals(
                TrimExcursionResult.TRIMMED,
                db.trimExcursionStartWithResult(tripId, trimmedStartTs, ringStore)
            )
            assertEquals(slotCount - 50, db.getPinnedSlotCountForExcursion(tripId))
            val inPlaceSizes = readRowSizes(tripId)
            assertTrue("Expected split AQLP rows <= 512 KiB, got $inPlaceSizes", inPlaceSizes.size >= 4)
            assertTrue(inPlaceSizes.all { it <= PinnedSliceCodec.DEFAULT_MAX_ROW_PAYLOAD_BYTES })
            val trimmedRead = db.getPinnedSlotsForExcursion(tripId)!!
            assertEquals(slotCount - 50, trimmedRead.size)
            assertEquals(slots[50], trimmedRead.first())
            assertEquals(slots.last(), trimmedRead.last())
            db.deleteExcursion(tripId)

            // 2. Coalesce re-pin path on a 2.4 MB single-row trip: write an actual new ring slot at
            //    endTs + 15s inside the excursion bounds so resolvedSlots.size > pinnedCount forces
            //    setExcursionPinned -> getPinnedSlotsForExcursionStrict to read and rewrite the 2.4 MB row
            val extraTs = endTs + 15L
            for (k in (slotCount - 5) until slotCount) {
                writeRingSample(ringStore, slots[k].bucketEpochSec, slots[k].co2PpmMean)
            }
            writeRingSample(ringStore, extraTs, 912)
            val repinId = insertOversizedTrip("Legacy 2.4MB Coalesce Re-Pin", excursionEndTs = extraTs)
            db.coalesceMicroExcursionsAndRestoreRingPlaceIds(ringStore, nowSec = extraTs + 60L)
            assertEquals(slotCount + 1, db.getPinnedSlotCountForExcursion(repinId))
            val repinSizes = readRowSizes(repinId)
            assertTrue("Expected coalesce re-pin to split oversized row, got $repinSizes", repinSizes.size >= 4)
            assertTrue(repinSizes.all { it <= PinnedSliceCodec.DEFAULT_MAX_ROW_PAYLOAD_BYTES })
            val repinRead = db.getPinnedSlotsForExcursion(repinId)!!
            assertEquals(slotCount + 1, repinRead.size)
            assertEquals(extraTs, repinRead.last().bucketEpochSec)
            assertEquals(912, repinRead.last().co2PpmMean)
            db.deleteExcursion(repinId)

            // 3. Trim fallback path (getPinnedSlotsForExcursionStrictInRange + ring merge) on a 2.4 MB
            //    single-row trip: ring holds extraTs beyond pinned row endTs, forcing canTrimPinnedInPlace=false
            val fallbackId = insertOversizedTrip("Legacy 2.4MB Trim Fallback", excursionEndTs = extraTs)
            assertEquals(
                TrimExcursionResult.TRIMMED,
                db.trimExcursionStartWithResult(fallbackId, trimmedStartTs, ringStore)
            )
            assertEquals(slotCount + 1 - 50, db.getPinnedSlotCountForExcursion(fallbackId))
            val fallbackSizes = readRowSizes(fallbackId)
            assertTrue("Expected trim fallback to split oversized row, got $fallbackSizes", fallbackSizes.size >= 4)
            assertTrue(fallbackSizes.all { it <= PinnedSliceCodec.DEFAULT_MAX_ROW_PAYLOAD_BYTES })
            val fallbackRead = db.getPinnedSlotsForExcursion(fallbackId)!!
            assertEquals(slotCount + 1 - 50, fallbackRead.size)
            assertEquals(slots[50], fallbackRead.first())
            assertEquals(extraTs, fallbackRead.last().bucketEpochSec)
            assertEquals(912, fallbackRead.last().co2PpmMean)
            db.deleteExcursion(fallbackId)

            // 4. Background/explicit compaction on a 2.4 MB single-row legacy AQLP trip succeeds cleanly
            val compId = insertOversizedTrip("Legacy 2.4MB Compaction")
            assertEquals(1, db.compactSingleLegacyExcursionForTesting(compId))
            assertEquals(slotCount, db.getPinnedSlotCountForExcursion(compId))
            val compactedRead = db.getPinnedSlotsForExcursion(compId)!!
            assertEquals(slotCount, compactedRead.size)
            assertEquals(slots.first(), compactedRead.first())
            assertEquals(slots.last(), compactedRead.last())
        } finally {
            ringStore.close()
            db.close()
            context.deleteDatabase(dbName)
            tmpDir.deleteRecursively()
        }
    }
}
