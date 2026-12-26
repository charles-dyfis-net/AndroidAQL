package io.github.androidaql

import io.github.androidaql.storage.AqlRingBufferStore
import io.github.androidaql.storage.PinnedSliceCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PinnedSliceCodecTest {

    private fun generateRealisticSlots(count: Int, baseEpochSec: Long = 1_795_000_000L): List<AqlRingBufferStore.RingSlotRecord> {
        val out = ArrayList<AqlRingBufferStore.RingSlotRecord>(count)
        var ts = baseEpochSec
        var co2 = 620
        var pm25 = 40
        var pm10 = 50
        var temp = 215
        var hum = 440
        var bat = 98
        var rssi = -54
        var speed = 135
        var acc = 120
        for (i in 0 until count) {
            if (i > 0) {
                ts += if (i % 97 == 0) 45L else 15L
            }
            val gpsOn = (i / 200) % 2 == 0
            co2 = (co2 + ((i % 5) - 2)).coerceIn(400, 3000)
            val co2Min = (co2 - (i % 4)).coerceAtLeast(0)
            val co2Max = co2 + (i % 5)
            pm25 = (pm25 + ((i % 7) - 3) / 2).coerceIn(0, 5000)
            val pm25Max = (pm25 / 10) + if (i % 11 == 0) 1 else 0
            pm10 = (pm25 + (i % 3) * 10).coerceIn(0, 6000)
            val pm10Max = (pm10 / 10) + if (i % 13 == 0) 1 else 0
            if (i % 12 == 0) temp += if ((i / 12) % 2 == 0) 1 else -1
            hum = (hum + ((i % 3) - 1)).coerceIn(100, 950)
            if (i > 0 && i % 240 == 0 && bat > 10) bat--
            rssi = (-54 + ((i * 7) % 15) - 7).coerceIn(-120, -20)
            speed = (speed + ((i % 5) - 2) * 5).coerceIn(0, 2500)
            acc = (acc + ((i % 3) - 1) * 3).coerceIn(30, 500)

            out.add(
                AqlRingBufferStore.RingSlotRecord(
                    bucketEpochSec = ts,
                    sampleCount = 1 + (i % 12),
                    knownPlaceId = if (gpsOn) 0 else 1,
                    co2PpmMean = co2,
                    co2PpmMin = co2Min,
                    co2PpmMax = co2Max,
                    pm25MeanX10 = pm25,
                    pm25Max = pm25Max,
                    pm10MeanX10 = pm10,
                    pm10Max = pm10Max,
                    tempCMeanX10 = temp,
                    humidityMeanX10 = hum,
                    batteryPctLast = if (i % 500 == 0) 255 else bat,
                    rssiDbmLast = rssi,
                    speedMpsX100 = if (gpsOn) speed else AqlRingBufferStore.SENTINEL_UINT16,
                    gpsAccuracyMX10 = if (gpsOn) acc else AqlRingBufferStore.SENTINEL_UINT16
                )
            )
        }
        return out
    }

    private fun extractAql2ChunkPayloads(blob: ByteArray): List<ByteArray> {
        assertTrue(PinnedSliceCodec.isAql2Blob(blob))
        val buf = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        val chunkCount = buf.getInt(12)
        val lengths = IntArray(chunkCount)
        buf.position(PinnedSliceCodec.HEADER_SIZE_BYTES)
        for (i in 0 until chunkCount) {
            buf.int // first
            buf.int // last
            buf.short // slotCount
            buf.short // flags
            lengths[i] = buf.int
        }
        var offset = PinnedSliceCodec.HEADER_SIZE_BYTES + chunkCount * PinnedSliceCodec.CHUNK_INDEX_ENTRY_BYTES
        return lengths.map { len ->
            val slice = blob.copyOfRange(offset, offset + len)
            offset += len
            slice
        }
    }

    @Test
    fun testBitExactRoundTripAcrossAllFieldExtremes() {
        val extremeSlots = listOf(
            AqlRingBufferStore.RingSlotRecord(
                bucketEpochSec = 0L,
                sampleCount = 1,
                knownPlaceId = 0,
                co2PpmMean = 400,
                co2PpmMin = 0,
                co2PpmMax = 65535,
                pm25MeanX10 = 0,
                pm25Max = 0,
                pm10MeanX10 = 65535,
                pm10Max = 65535,
                tempCMeanX10 = -32768,
                humidityMeanX10 = 0,
                batteryPctLast = 0,
                rssiDbmLast = -128,
                speedMpsX100 = 65535,
                gpsAccuracyMX10 = 65535
            ),
            AqlRingBufferStore.RingSlotRecord(
                bucketEpochSec = 0xFFFF_FFF0L,
                sampleCount = 65535,
                knownPlaceId = 65535,
                co2PpmMean = 65535,
                co2PpmMin = 65535,
                co2PpmMax = 0, // inverted synthetic max < mean
                pm25MeanX10 = 65535,
                pm25Max = 65535,
                pm10MeanX10 = 0, // inverted synthetic pm10 < pm25
                pm10Max = 0,
                tempCMeanX10 = 32767,
                humidityMeanX10 = 65535,
                batteryPctLast = 255,
                rssiDbmLast = 127,
                speedMpsX100 = 0,
                gpsAccuracyMX10 = 0
            ),
            AqlRingBufferStore.RingSlotRecord(
                bucketEpochSec = 0xFFFF_FFF0L, // duplicate zero-step timestamp
                sampleCount = 2,
                knownPlaceId = 1,
                co2PpmMean = 500,
                co2PpmMin = 495,
                co2PpmMax = 510,
                pm25MeanX10 = 125,
                pm25Max = 13,
                pm10MeanX10 = 145,
                pm10Max = 15,
                tempCMeanX10 = -253,
                humidityMeanX10 = 450,
                batteryPctLast = 100,
                rssiDbmLast = -42,
                speedMpsX100 = 150,
                gpsAccuracyMX10 = 80
            ),
            AqlRingBufferStore.RingSlotRecord(
                bucketEpochSec = 1_795_000_007L, // unaligned jump backward
                sampleCount = 5,
                knownPlaceId = 0,
                co2PpmMean = 505,
                co2PpmMin = 505,
                co2PpmMax = 505,
                pm25MeanX10 = 120,
                pm25Max = 12,
                pm10MeanX10 = 120,
                pm10Max = 12,
                tempCMeanX10 = 235,
                humidityMeanX10 = 448,
                batteryPctLast = 255,
                rssiDbmLast = -128,
                speedMpsX100 = 65535,
                gpsAccuracyMX10 = 65535
            )
        )

        val blob = PinnedSliceCodec.encode(extremeSlots)
        assertTrue(PinnedSliceCodec.isAql2Blob(blob))
        assertEquals(extremeSlots.size, PinnedSliceCodec.readSlotCount(blob))
        assertEquals(extremeSlots, PinnedSliceCodec.decode(blob))
        assertEquals(extremeSlots, AqlRingBufferStore.decodePinnedBlob(blob))
    }

    @Test
    fun testEmptySingleAndMultiChunkCompressionAndSeek() {
        // Empty
        val emptyBlob = PinnedSliceCodec.encode(emptyList())
        assertTrue(PinnedSliceCodec.isAql2Blob(emptyBlob))
        assertEquals(16, emptyBlob.size)
        assertEquals(0, PinnedSliceCodec.readSlotCount(emptyBlob))
        assertTrue(PinnedSliceCodec.decode(emptyBlob).isEmpty())

        // Single slot (never expands beyond header + index + raw 32 bytes)
        val oneSlot = generateRealisticSlots(1)
        val oneBlob = PinnedSliceCodec.encode(oneSlot)
        assertEquals(1, PinnedSliceCodec.readSlotCount(oneBlob))
        assertEquals(oneSlot, PinnedSliceCodec.decode(oneBlob))
        assertTrue(oneBlob.size <= PinnedSliceCodec.HEADER_SIZE_BYTES + PinnedSliceCodec.CHUNK_INDEX_ENTRY_BYTES + 32)

        // Multi-chunk realistic telemetry (3,000 slots = 3 chunks at 1,024 slots/chunk)
        val slots = generateRealisticSlots(3_000)
        val blob = PinnedSliceCodec.encode(slots)
        val rawBytes = slots.size * AqlRingBufferStore.SLOT_SIZE_BYTES
        val ratio = rawBytes.toDouble() / blob.size.toDouble()

        assertTrue("Expected > 6x lossless compression on realistic telemetry, got ${"%.2f".format(ratio)}x", ratio > 6.0)
        assertEquals(slots.size, PinnedSliceCodec.readSlotCount(blob))
        assertEquals(
            slots.size,
            PinnedSliceCodec.readSlotCountFromHeader(blob.copyOfRange(0, 16), blob.size)
        )
        assertEquals(slots, PinnedSliceCodec.decode(blob))

        // Range seeking across chunk boundaries
        val midStart = slots[900].bucketEpochSec
        val midEnd = slots[1300].bucketEpochSec
        assertEquals(
            slots.subList(900, 1301),
            PinnedSliceCodec.decodeRange(blob, midStart, midEnd)
        )

        // Range seeking strictly within last chunk
        val tailStart = slots[2500].bucketEpochSec
        val tailEnd = slots[2999].bucketEpochSec
        assertEquals(
            slots.subList(2500, 3000),
            PinnedSliceCodec.decodeRange(blob, tailStart, tailEnd)
        )

        // Out-of-range and inverted queries
        assertTrue(PinnedSliceCodec.decodeRange(blob, 0L, slots.first().bucketEpochSec - 1L).isEmpty())
        assertTrue(PinnedSliceCodec.decodeRange(blob, midEnd, midStart).isEmpty())
    }

    @Test
    fun testBoundaryTrimPreservesUntouchedInteriorChunksVerbatim() {
        val slots = generateRealisticSlots(3_000) // Chunks: [0..1023], [1024..2047], [2048..2999]
        val original = PinnedSliceCodec.encode(slots, chunkMaxSlots = 1024)
        val origChunks = extractAql2ChunkPayloads(original)
        assertEquals(3, origChunks.size)

        // Trim start partway into chunk 0: chunks 1 and 2 must be copied byte-for-byte verbatim
        val trimStartTs = slots[400].bucketEpochSec
        val trimmedStart = PinnedSliceCodec.trimRange(
            original,
            trimStartTs,
            slots.last().bucketEpochSec,
            writeCompressed = true
        ) as PinnedSliceCodec.TrimResult.Trimmed
        assertEquals(1, trimmedStart.rows.size)
        assertEquals(slots.subList(400, slots.size), PinnedSliceCodec.decode(trimmedStart.rows.single().payload))
        val afterStartChunks = extractAql2ChunkPayloads(trimmedStart.rows.single().payload)
        assertEquals(3, afterStartChunks.size)
        assertArrayEquals(origChunks[1], afterStartChunks[1])
        assertArrayEquals(origChunks[2], afterStartChunks[2])

        // Trim end partway into chunk 2: chunks 0 and 1 must be copied byte-for-byte verbatim
        val trimEndTs = slots[2500].bucketEpochSec
        val trimmedEnd = PinnedSliceCodec.trimRange(
            original,
            slots.first().bucketEpochSec,
            trimEndTs,
            writeCompressed = true
        ) as PinnedSliceCodec.TrimResult.Trimmed
        assertEquals(1, trimmedEnd.rows.size)
        assertEquals(slots.subList(0, 2501), PinnedSliceCodec.decode(trimmedEnd.rows.single().payload))
        val afterEndChunks = extractAql2ChunkPayloads(trimmedEnd.rows.single().payload)
        assertEquals(3, afterEndChunks.size)
        assertArrayEquals(origChunks[0], afterEndChunks[0])
        assertArrayEquals(origChunks[1], afterEndChunks[1])

        // Trim both sides to drop chunk 0 and chunk 2 completely, keeping only chunk 1 verbatim
        val onlyMid = PinnedSliceCodec.trimRange(
            original,
            slots[1024].bucketEpochSec,
            slots[2047].bucketEpochSec,
            writeCompressed = true
        ) as PinnedSliceCodec.TrimResult.Trimmed
        assertEquals(1, onlyMid.rows.size)
        assertEquals(slots.subList(1024, 2048), PinnedSliceCodec.decode(onlyMid.rows.single().payload))
        val midChunks = extractAql2ChunkPayloads(onlyMid.rows.single().payload)
        assertEquals(1, midChunks.size)
        assertArrayEquals(origChunks[1], midChunks[0])

        // Trim completely out of range -> Empty (not Unreadable)
        assertEquals(
            PinnedSliceCodec.TrimResult.Empty,
            PinnedSliceCodec.trimRange(
                original,
                slots.last().bucketEpochSec + 15L,
                slots.last().bucketEpochSec + 300L,
                writeCompressed = true
            )
        )
    }

    @Test
    fun testLegacyAqlpCompatibilityAndRowBlobSplitting() {
        val slots = generateRealisticSlots(500)
        val legacyBlob = PinnedSliceCodec.encodeLegacyAqlp(slots)

        assertTrue(PinnedSliceCodec.isLegacyAqlpBlob(legacyBlob))
        assertFalse(PinnedSliceCodec.isAql2Blob(legacyBlob))
        assertEquals(500, PinnedSliceCodec.readSlotCount(legacyBlob))
        assertEquals(
            500,
            PinnedSliceCodec.readSlotCountFromHeader(legacyBlob.copyOfRange(0, 16), legacyBlob.size)
        )
        assertEquals(slots, AqlRingBufferStore.decodePinnedBlob(legacyBlob))
        assertEquals(
            slots.subList(100, 201),
            PinnedSliceCodec.decodeRange(legacyBlob, slots[100].bucketEpochSec, slots[200].bucketEpochSec)
        )

        // Trimming a legacy AQLP blob with writeCompressed=true upgrades it to AQL2
        val trimmedLegacyToAql2 = PinnedSliceCodec.trimRange(
            legacyBlob,
            slots[50].bucketEpochSec,
            slots[400].bucketEpochSec,
            writeCompressed = true
        ) as PinnedSliceCodec.TrimResult.Trimmed
        assertEquals(1, trimmedLegacyToAql2.rows.size)
        assertTrue(PinnedSliceCodec.isAql2Blob(trimmedLegacyToAql2.rows.single().payload))
        assertEquals(slots.subList(50, 401), PinnedSliceCodec.decode(trimmedLegacyToAql2.rows.single().payload))

        // Phase 2 (0.7.0+) defaults: emit compressed AQL2 on encode and trim
        assertTrue(PinnedSliceCodec.ENABLE_AQL2_WRITES)
        val defaultEncoded = AqlRingBufferStore.encodePinnedBlob(slots)
        assertTrue(PinnedSliceCodec.isAql2Blob(defaultEncoded))
        assertEquals(slots, AqlRingBufferStore.decodePinnedBlob(defaultEncoded))

        val trimmedDefault = PinnedSliceCodec.trimRange(
            defaultEncoded,
            slots[50].bucketEpochSec,
            slots[400].bucketEpochSec
        ) as PinnedSliceCodec.TrimResult.Trimmed
        assertEquals(1, trimmedDefault.rows.size)
        assertTrue(PinnedSliceCodec.isAql2Blob(trimmedDefault.rows.single().payload))
        assertEquals(slots.subList(50, 401), PinnedSliceCodec.decode(trimmedDefault.rows.single().payload))

        // Explicit writeCompressed=false trims AQL2 back to legacy AQLP cleanly
        val trimmedLegacyOut = PinnedSliceCodec.trimRange(
            defaultEncoded,
            slots[50].bucketEpochSec,
            slots[400].bucketEpochSec,
            writeCompressed = false
        ) as PinnedSliceCodec.TrimResult.Trimmed
        assertEquals(1, trimmedLegacyOut.rows.size)
        assertTrue(PinnedSliceCodec.isLegacyAqlpBlob(trimmedLegacyOut.rows.single().payload))
        assertEquals(slots.subList(50, 401), PinnedSliceCodec.decode(trimmedLegacyOut.rows.single().payload))

        // Finding #1: trimming a large AQL2 blob with writeCompressed=false splits AQLP rows <= 512 KiB
        val largeSlots = generateRealisticSlots(20_000)
        val largeAql2 = PinnedSliceCodec.encode(largeSlots)
        val trimmedLargeAqlp = PinnedSliceCodec.trimRange(
            largeAql2,
            largeSlots[10].bucketEpochSec,
            largeSlots[19_989].bucketEpochSec,
            writeCompressed = false
        ) as PinnedSliceCodec.TrimResult.Trimmed
        assertTrue("Expected multiple AQLP rows <= 512 KiB, got ${trimmedLargeAqlp.rows.size}", trimmedLargeAqlp.rows.size >= 2)
        for (row in trimmedLargeAqlp.rows) {
            assertTrue(PinnedSliceCodec.isLegacyAqlpBlob(row.payload))
            assertTrue(
                "Row exceeded DEFAULT_MAX_ROW_PAYLOAD_BYTES: ${row.payload.size}",
                row.payload.size <= PinnedSliceCodec.DEFAULT_MAX_ROW_PAYLOAD_BYTES
            )
        }
        assertEquals(
            largeSlots.subList(10, 19_990),
            trimmedLargeAqlp.rows.flatMap { PinnedSliceCodec.decode(it.payload) }
        )

        // Multi-row splitting keeps row blobs bounded along chunk boundaries (both AQL2 and AQLP)
        val longSlots = generateRealisticSlots(3_000)
        val aql2Rows = PinnedSliceCodec.encodeRowBlobs(
            slots = longSlots,
            chunkMaxSlots = 512,
            maxRowPayloadBytes = 600,
            writeCompressed = true
        )
        assertTrue("Expected multi-row AQL2 split for tight byte cap, got ${aql2Rows.size}", aql2Rows.size >= 3)
        assertEquals(longSlots.size, aql2Rows.sumOf { it.slotCount })
        for (i in 1 until aql2Rows.size) {
            assertTrue(aql2Rows[i].startEpochSec > aql2Rows[i - 1].endEpochSec)
        }
        assertEquals(longSlots, aql2Rows.flatMap { PinnedSliceCodec.decode(it.payload) })

        val legacyRows = PinnedSliceCodec.encodeRowBlobs(
            slots = longSlots,
            maxRowPayloadBytes = 32_768,
            writeCompressed = false
        )
        assertTrue("Expected multi-row legacy AQLP split, got ${legacyRows.size}", legacyRows.size >= 3)
        assertTrue(legacyRows.all { PinnedSliceCodec.isLegacyAqlpBlob(it.payload) })
        assertEquals(longSlots, legacyRows.flatMap { PinnedSliceCodec.decode(it.payload) })
    }

    @Test
    fun testMalformedAndCorruptBlobsFailSafelyAndStrictly() {
        assertTrue(PinnedSliceCodec.decode(ByteArray(0)).isEmpty())
        assertTrue(PinnedSliceCodec.decode("NOPE123456789012".toByteArray()).isEmpty())
        assertEquals(0, PinnedSliceCodec.readSlotCount("NOPE123456789012".toByteArray()))
        assertEquals(PinnedSliceCodec.HeaderReadResult.Unreadable, PinnedSliceCodec.inspectHeader(ByteArray(0)))
        assertEquals(
            PinnedSliceCodec.HeaderReadResult.Unreadable,
            PinnedSliceCodec.inspectHeader("NOPE123456789012".toByteArray())
        )
        assertEquals(
            PinnedSliceCodec.DecodeResult.Unreadable,
            PinnedSliceCodec.decodeStrict("NOPE123456789012".toByteArray())
        )

        // Valid empty AQL2 and AQLP blobs are Valid(0), NOT Unreadable
        val emptyAql2 = PinnedSliceCodec.encode(emptyList())
        val emptyAqlp = PinnedSliceCodec.encodeLegacyAqlp(emptyList())
        assertEquals(PinnedSliceCodec.HeaderReadResult.Valid(0), PinnedSliceCodec.inspectHeader(emptyAql2))
        assertEquals(PinnedSliceCodec.HeaderReadResult.Valid(0), PinnedSliceCodec.inspectHeader(emptyAqlp))
        assertEquals(PinnedSliceCodec.DecodeResult.Success(emptyList()), PinnedSliceCodec.decodeStrict(emptyAql2))
        assertEquals(PinnedSliceCodec.DecodeResult.Success(emptyList()), PinnedSliceCodec.decodeStrict(emptyAqlp))

        // Truncated legacy AQLP salvage preserved
        val twoSlots = generateRealisticSlots(2)
        val truncatedLegacy = PinnedSliceCodec.encodeLegacyAqlp(twoSlots).copyOf(8 + 32 + 10)
        assertEquals(PinnedSliceCodec.HeaderReadResult.Valid(1), PinnedSliceCodec.inspectHeader(truncatedLegacy))
        assertEquals(
            PinnedSliceCodec.DecodeResult.Success(twoSlots.subList(0, 1)),
            PinnedSliceCodec.decodeStrict(truncatedLegacy)
        )

        // Unsupported version (v2) and unsupported codec (99) are strictly Unreadable
        val valid = PinnedSliceCodec.encode(generateRealisticSlots(200))
        val futureVersion = valid.copyOf().also { it[4] = 2.toByte() }
        val futureCodec = valid.copyOf().also { it[5] = 99.toByte() }
        for (unsupported in listOf(futureVersion, futureCodec)) {
            assertEquals(PinnedSliceCodec.HeaderReadResult.Unreadable, PinnedSliceCodec.inspectHeader(unsupported))
            assertEquals(PinnedSliceCodec.DecodeResult.Unreadable, PinnedSliceCodec.decodeStrict(unsupported))
            assertEquals(
                PinnedSliceCodec.TrimResult.Unreadable,
                PinnedSliceCodec.trimRange(unsupported, 0L, Long.MAX_VALUE, writeCompressed = true)
            )
            assertEquals(
                PinnedSliceCodec.TrimResult.Unreadable,
                PinnedSliceCodec.trimRange(unsupported, 0L, Long.MAX_VALUE, writeCompressed = false)
            )
        }

        // Bogus huge counts in AQL2 header must not OOM or throw
        val bogusHeader = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("AQL2".toByteArray(Charsets.US_ASCII))
            put(1.toByte())
            put(1.toByte())
            putShort(1024.toShort())
            putInt(Int.MAX_VALUE)
            putInt(1_000_000)
        }.array()
        assertEquals(0, PinnedSliceCodec.readSlotCount(bogusHeader))
        assertEquals(PinnedSliceCodec.HeaderReadResult.Unreadable, PinnedSliceCodec.inspectHeader(bogusHeader))
        assertTrue(PinnedSliceCodec.decode(bogusHeader).isEmpty())
        assertEquals(
            PinnedSliceCodec.TrimResult.Unreadable,
            PinnedSliceCodec.trimRange(bogusHeader, 0L, Long.MAX_VALUE, writeCompressed = true)
        )

        // Multi-chunk AQL2 with one corrupt chunk: lenient decode keeps healthy chunks,
        // strict decode & trim needing that chunk report Unreadable, trim dropping that chunk succeeds
        val multiSlots = generateRealisticSlots(2_500) // 3 chunks: [0..1023], [1024..2047], [2048..2499]
        val multiBlob = PinnedSliceCodec.encode(multiSlots, chunkMaxSlots = 1024)
        val corruptedChunk0 = multiBlob.copyOf()
        val chunk0Offset = PinnedSliceCodec.HEADER_SIZE_BYTES + 3 * PinnedSliceCodec.CHUNK_INDEX_ENTRY_BYTES
        for (i in chunk0Offset until (chunk0Offset + 16)) {
            corruptedChunk0[i] = (corruptedChunk0[i].toInt() xor 0xA5).toByte()
        }
        // Lenient display decode still returns chunks 1 & 2
        assertEquals(multiSlots.subList(1024, 2_500), PinnedSliceCodec.decode(corruptedChunk0))
        // Strict decode fails
        assertEquals(PinnedSliceCodec.DecodeResult.Unreadable, PinnedSliceCodec.decodeStrict(corruptedChunk0))
        // Trim needing part of corrupt chunk 0 fails strictly (both compressed and Phase-1 uncompressed)
        assertEquals(
            PinnedSliceCodec.TrimResult.Unreadable,
            PinnedSliceCodec.trimRange(
                corruptedChunk0,
                multiSlots[500].bucketEpochSec,
                multiSlots.last().bucketEpochSec,
                writeCompressed = true
            )
        )
        assertEquals(
            PinnedSliceCodec.TrimResult.Unreadable,
            PinnedSliceCodec.trimRange(
                corruptedChunk0,
                multiSlots[500].bucketEpochSec,
                multiSlots.last().bucketEpochSec,
                writeCompressed = false
            )
        )
        // Trim dropping all of corrupt chunk 0 succeeds cleanly because chunk 0 is outside the kept span
        val droppedCorrupt = PinnedSliceCodec.trimRange(
            corruptedChunk0,
            multiSlots[1024].bucketEpochSec,
            multiSlots.last().bucketEpochSec,
            writeCompressed = true
        ) as PinnedSliceCodec.TrimResult.Trimmed
        assertEquals(
            multiSlots.subList(1024, 2_500),
            droppedCorrupt.rows.flatMap { PinnedSliceCodec.decode(it.payload) }
        )
    }
}
