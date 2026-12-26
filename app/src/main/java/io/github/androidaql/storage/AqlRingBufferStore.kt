package io.github.androidaql.storage

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Constant-size circular binary time-series store (`.aqlring`),
 * implementing the byte-level layout specified in `docs/binary_storage_format.md`.
 *
 * - File Header: 64 bytes (`AQLRING1`)
 * - Archive Descriptor: 1 * 32 = 32 bytes
 * - Archive 0 (High-Res): 15s step, 80,640 slots (14 days)
 * - Total Constant Size: 2,580,576 bytes (~2.58 MB)
 */
class AqlRingBufferStore(
    val file: File,
    val deviceId: Long = 1L,
    val archiveSpecs: List<ArchiveSpec> = DEFAULT_ARCHIVES
) : Closeable {

    data class ArchiveSpec(
        val stepSec: Int,
        val slotCount: Int
    )

    data class ArchiveDescriptor(
        val index: Int,
        val stepSec: Int,
        val slotCount: Int,
        val slotSizeBytes: Int,
        val dataOffsetBytes: Int,
        var lastBucketSec: Long
    )

    data class RawSampleInput(
        val timestampEpochSec: Long,
        val knownPlaceId: Int,
        val co2Ppm: Int,
        val pm25Ugm3: Int,
        val pm10Ugm3: Int,
        val tempC: Float,
        val humidityPct: Float,
        val batteryPct: Int = 255,
        val rssiDbm: Int = -128,
        val speedMps: Float? = null,
        val gpsAccuracyM: Float? = null
    )

    data class RingSlotRecord(
        val bucketEpochSec: Long,
        val sampleCount: Int,
        val knownPlaceId: Int,
        val co2PpmMean: Int,
        val co2PpmMin: Int,
        val co2PpmMax: Int,
        val pm25MeanX10: Int,
        val pm25Max: Int,
        val pm10MeanX10: Int,
        val pm10Max: Int,
        val tempCMeanX10: Int,
        val humidityMeanX10: Int,
        val batteryPctLast: Int,
        val rssiDbmLast: Int,
        val speedMpsX100: Int,
        val gpsAccuracyMX10: Int
    ) {
        val pm25Mean: Float get() = pm25MeanX10 / 10.0f
        val pm10Mean: Float get() = pm10MeanX10 / 10.0f
        val tempCMean: Float get() = tempCMeanX10 / 10.0f
        val humidityPctMean: Float get() = humidityMeanX10 / 10.0f
        val speedMps: Float? get() = if (speedMpsX100 == SENTINEL_UINT16) null else speedMpsX100 / 100.0f
        val gpsAccuracyM: Float? get() = if (gpsAccuracyMX10 == SENTINEL_UINT16) null else gpsAccuracyMX10 / 10.0f
    }

    data class SliceStatistics(
        val slotCount: Int,
        val totalSamples: Int,
        val durationSec: Long,
        val co2Min: Int,
        val co2Max: Int,
        val co2Mean: Float,
        val co2Median: Int,
        val co2P95: Int,
        val minutesCo2Above1000: Float,
        val pm25Mean: Float,
        val pm25P50: Float,
        val pm25P95: Float,
        val pm25Max: Int,
        val pm10Mean: Float,
        val pm10P50: Float,
        val pm10P95: Float,
        val pm10Max: Int,
        val tempCMean: Float,
        val tempCP50: Float,
        val tempCP95: Float,
        val tempCMax: Float,
        val humidityMean: Float,
        val humidityP50: Float,
        val humidityP95: Float,
        val humidityMax: Float,
        val totalDistanceMetersEstimate: Float
    )

    private data class ActiveSlotBuffer(
        val bucketEpochSec: Long,
        val slotOffset: Long,
        var record: RingSlotRecord,
        var dirty: Boolean
    )

    private val raf: RandomAccessFile
    private val channel get() = raf.channel
    private val descriptors = mutableListOf<ArchiveDescriptor>()
    private val activeSlots = HashMap<Int, ActiveSlotBuffer>()
    private val lastPersistedHeaderBucketSec = HashMap<Int, Long>()

    init {
        file.parentFile?.mkdirs()
        val exists = file.exists() && file.length() >= HEADER_SIZE + archiveSpecs.size * ARCHIVE_DESC_SIZE
        raf = RandomAccessFile(file, "rw")
        if (!exists || !verifyAndLoadHeader()) {
            initializeNewFile()
        }
    }

    private fun verifyAndLoadHeader(): Boolean {
        val headerBuf = ByteBuffer.allocate(HEADER_SIZE)
            .order(ByteOrder.LITTLE_ENDIAN)
        if (!readFullyAt(0L, headerBuf)) return false
        headerBuf.flip()

        val magicBytes = ByteArray(8)
        headerBuf.get(magicBytes)
        if (String(magicBytes, Charsets.US_ASCII) != MAGIC_HEADER) return false

        val version = headerBuf.int
        val archiveCount = headerBuf.int
        if (version != FORMAT_VERSION) return false

        if (archiveCount > archiveSpecs.size && archiveSpecs.size == 1) {
            return migrateMultiArchiveToSingleArchive()
        }
        if (archiveCount != archiveSpecs.size) return false

        val descBuf = ByteBuffer.allocate(archiveCount * ARCHIVE_DESC_SIZE)
            .order(ByteOrder.LITTLE_ENDIAN)
        if (!readFullyAt(HEADER_SIZE.toLong(), descBuf)) return false
        descBuf.flip()

        descriptors.clear()
        activeSlots.clear()
        lastPersistedHeaderBucketSec.clear()
        for (i in 0 until archiveCount) {
            val stepSec = descBuf.int
            val slotCount = descBuf.int
            val slotSizeBytes = descBuf.int
            val dataOffsetBytes = descBuf.int
            val lastBucketSec = descBuf.long
            descBuf.long // reserved
            if (stepSec != archiveSpecs[i].stepSec ||
                slotCount != archiveSpecs[i].slotCount ||
                slotSizeBytes != SLOT_SIZE_BYTES
            ) {
                return false
            }
            val desc = ArchiveDescriptor(
                index = i,
                stepSec = stepSec,
                slotCount = slotCount,
                slotSizeBytes = slotSizeBytes,
                dataOffsetBytes = dataOffsetBytes,
                lastBucketSec = lastBucketSec
            )
            lastPersistedHeaderBucketSec[i] = lastBucketSec
            recoverArchiveLastBucketFromData(desc)
            descriptors.add(desc)
        }
        return true
    }

    /**
     * Migrates an existing multi-archive `AQLRING1` file in-place to a single-archive
     * file when Archive 0 matches `archiveSpecs[0]`, preserving all 14-day data and
     * truncating the unused lower-resolution rollup regions.
     */
    private fun migrateMultiArchiveToSingleArchive(): Boolean {
        val descBuf = ByteBuffer.allocate(ARCHIVE_DESC_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        if (!readFullyAt(HEADER_SIZE.toLong(), descBuf)) return false
        descBuf.flip()

        val stepSec = descBuf.int
        val slotCount = descBuf.int
        val slotSizeBytes = descBuf.int
        val oldDataOffsetBytes = descBuf.int
        val lastBucketSec = descBuf.long
        descBuf.long // reserved

        val spec = archiveSpecs[0]
        if (stepSec != spec.stepSec ||
            slotCount != spec.slotCount ||
            slotSizeBytes != SLOT_SIZE_BYTES
        ) {
            return false
        }

        val newDataOffsetBytes = HEADER_SIZE + ARCHIVE_DESC_SIZE
        val dataBytes = slotCount.toLong() * SLOT_SIZE_BYTES.toLong()
        if (oldDataOffsetBytes < newDataOffsetBytes ||
            raf.length() < oldDataOffsetBytes.toLong() + dataBytes
        ) {
            return false
        }

        if (oldDataOffsetBytes > newDataOffsetBytes) {
            val chunkSize = min(65536L, dataBytes).toInt()
            val copyBuf = ByteBuffer.allocate(chunkSize)
            var copied = 0L
            while (copied < dataBytes) {
                val toCopy = min(chunkSize.toLong(), dataBytes - copied).toInt()
                copyBuf.clear()
                copyBuf.limit(toCopy)
                if (!readFullyAt(oldDataOffsetBytes.toLong() + copied, copyBuf)) return false
                copyBuf.flip()
                writeFullyAt(newDataOffsetBytes.toLong() + copied, copyBuf)
                copied += toCopy
            }
        }

        val countBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(1)
        countBuf.flip()
        writeFullyAt(12L, countBuf)

        val newDescBuf = ByteBuffer.allocate(ARCHIVE_DESC_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(stepSec)
            putInt(slotCount)
            putInt(slotSizeBytes)
            putInt(newDataOffsetBytes)
            putLong(lastBucketSec)
            putLong(0L)
            flip()
        }
        writeFullyAt(HEADER_SIZE.toLong(), newDescBuf)

        raf.setLength(newDataOffsetBytes.toLong() + dataBytes)
        channel.force(true)

        descriptors.clear()
        activeSlots.clear()
        lastPersistedHeaderBucketSec.clear()
        val migratedDesc = ArchiveDescriptor(
            index = 0,
            stepSec = stepSec,
            slotCount = slotCount,
            slotSizeBytes = slotSizeBytes,
            dataOffsetBytes = newDataOffsetBytes,
            lastBucketSec = lastBucketSec
        )
        lastPersistedHeaderBucketSec[0] = lastBucketSec
        recoverArchiveLastBucketFromData(migratedDesc)
        descriptors.add(migratedDesc)
        return true
    }

    private fun recoverArchiveLastBucketFromData(desc: ArchiveDescriptor) {
        val dataBytes = desc.slotCount.toLong() * SLOT_SIZE_BYTES.toLong()
        if (dataBytes <= 0L) return
        val chunkSize = min(65536L, dataBytes).toInt()
        val chunkBuf = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
        var pos = desc.dataOffsetBytes.toLong()
        var remaining = dataBytes
        var maxBucketSec = desc.lastBucketSec
        while (remaining > 0L) {
            val toRead = min(chunkSize.toLong(), remaining).toInt()
            chunkBuf.clear()
            chunkBuf.limit(toRead)
            if (!readFullyAt(pos, chunkBuf)) break
            val slotsInChunk = toRead / SLOT_SIZE_BYTES
            for (i in 0 until slotsInChunk) {
                val base = i * SLOT_SIZE_BYTES
                val sampleCount = chunkBuf.getShort(base + 4).toInt() and 0xFFFF
                if (sampleCount > 0) {
                    val bucketEpochSec = chunkBuf.getInt(base).toLong() and 0xFFFF_FFFFL
                    if (bucketEpochSec > maxBucketSec) {
                        maxBucketSec = bucketEpochSec
                    }
                }
            }
            pos += toRead
            remaining -= toRead
        }
        if (maxBucketSec > desc.lastBucketSec) {
            desc.lastBucketSec = maxBucketSec
        }
    }

    private fun readFullyAt(offset: Long, buf: ByteBuffer): Boolean {
        var pos = offset
        while (buf.hasRemaining()) {
            val n = channel.read(buf, pos)
            if (n <= 0) return false
            pos += n
        }
        return true
    }

    private fun writeFullyAt(offset: Long, buf: ByteBuffer) {
        var pos = offset
        while (buf.hasRemaining()) {
            pos += channel.write(buf, pos)
        }
    }

    private fun initializeNewFile() {
        val headerSectionSize = HEADER_SIZE + archiveSpecs.size * ARCHIVE_DESC_SIZE
        var nextDataOffset = headerSectionSize
        descriptors.clear()
        activeSlots.clear()
        lastPersistedHeaderBucketSec.clear()
        for ((idx, spec) in archiveSpecs.withIndex()) {
            descriptors.add(
                ArchiveDescriptor(
                    index = idx,
                    stepSec = spec.stepSec,
                    slotCount = spec.slotCount,
                    slotSizeBytes = SLOT_SIZE_BYTES,
                    dataOffsetBytes = nextDataOffset,
                    lastBucketSec = -1L
                )
            )
            lastPersistedHeaderBucketSec[idx] = -1L
            nextDataOffset += spec.slotCount * SLOT_SIZE_BYTES
        }

        raf.setLength(nextDataOffset.toLong())
        val buf = ByteBuffer.allocate(headerSectionSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(MAGIC_HEADER.toByteArray(Charsets.US_ASCII))
        buf.putInt(FORMAT_VERSION)
        buf.putInt(archiveSpecs.size)
        buf.putLong(deviceId)
        buf.putLong(System.currentTimeMillis())
        buf.position(HEADER_SIZE)

        for (desc in descriptors) {
            buf.putInt(desc.stepSec)
            buf.putInt(desc.slotCount)
            buf.putInt(desc.slotSizeBytes)
            buf.putInt(desc.dataOffsetBytes)
            buf.putLong(desc.lastBucketSec)
            buf.putLong(0L)
        }
        buf.flip()
        channel.position(0)
        while (buf.hasRemaining()) {
            channel.write(buf)
        }
        // Zero out all archive data regions so newly allocated files never contain garbage
        clearDataRegion(headerSectionSize.toLong(), (nextDataOffset - headerSectionSize).toLong())
        channel.force(true)
    }

    private fun clearDataRegion(startOffset: Long, byteLength: Long) {
        val zeroChunk = ByteBuffer.allocate(min(65536L, byteLength).toInt())
        var remaining = byteLength
        var pos = startOffset
        while (remaining > 0) {
            zeroChunk.clear()
            val toWrite = min(zeroChunk.capacity().toLong(), remaining).toInt()
            zeroChunk.limit(toWrite)
            channel.write(zeroChunk, pos)
            pos += toWrite
            remaining -= toWrite
        }
    }

    @Synchronized
    fun writeSample(sample: RawSampleInput) {
        for (desc in descriptors) {
            writeSampleToArchive(desc, sample)
        }
    }

    private fun clearSkippedSlotsIfAdvancing(desc: ArchiveDescriptor, bucketSec: Long) {
        val step = desc.stepSec.toLong()
        if (desc.lastBucketSec >= 0L && bucketSec > desc.lastBucketSec) {
            val stepsElapsed = (bucketSec - desc.lastBucketSec) / step
            if (stepsElapsed >= desc.slotCount) {
                clearDataRegion(
                    desc.dataOffsetBytes.toLong(),
                    (desc.slotCount * SLOT_SIZE_BYTES).toLong()
                )
            } else if (stepsElapsed >= 64L) {
                val firstClearSlotIdx = Math.floorMod((desc.lastBucketSec / step) + 1L, desc.slotCount.toLong()).toInt()
                val totalToClear = stepsElapsed.toInt()
                val firstSpan = min(totalToClear, desc.slotCount - firstClearSlotIdx)
                clearDataRegion(
                    desc.dataOffsetBytes.toLong() + firstClearSlotIdx.toLong() * SLOT_SIZE_BYTES,
                    firstSpan.toLong() * SLOT_SIZE_BYTES
                )
                if (totalToClear > firstSpan) {
                    clearDataRegion(
                        desc.dataOffsetBytes.toLong(),
                        (totalToClear - firstSpan).toLong() * SLOT_SIZE_BYTES
                    )
                }
            } else {
                val zeroSlot = ByteBuffer.allocate(SLOT_SIZE_BYTES)
                val lastBucketIndex = desc.lastBucketSec / step
                for (k in 1..stepsElapsed) {
                    val skippedSlotIdx = ((lastBucketIndex + k) % desc.slotCount).toInt()
                    val offset = desc.dataOffsetBytes.toLong() + skippedSlotIdx.toLong() * SLOT_SIZE_BYTES
                    zeroSlot.clear()
                    channel.write(zeroSlot, offset)
                }
            }
        }
    }

    private fun persistLastBucketHeader(desc: ArchiveDescriptor) {
        val descLastBucketOffset = (HEADER_SIZE + desc.index * ARCHIVE_DESC_SIZE + 16).toLong()
        val lbBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(desc.lastBucketSec)
        lbBuf.flip()
        channel.write(lbBuf, descLastBucketOffset)
        lastPersistedHeaderBucketSec[desc.index] = desc.lastBucketSec
    }

    private fun updateLastBucketIfNewer(
        desc: ArchiveDescriptor,
        bucketSec: Long,
        forcePersistHeader: Boolean = false
    ) {
        if (bucketSec > desc.lastBucketSec) {
            desc.lastBucketSec = bucketSec
        }
        if (desc.lastBucketSec >= 0L) {
            val persisted = lastPersistedHeaderBucketSec[desc.index] ?: -1L
            if (forcePersistHeader || persisted < 0L || (desc.lastBucketSec - persisted) >= HEADER_PERSIST_INTERVAL_SEC) {
                persistLastBucketHeader(desc)
            }
        }
    }

    private fun flushActiveSlot(archiveIndex: Int) {
        val active = activeSlots[archiveIndex] ?: return
        if (active.dirty) {
            writeSlotAtOffset(active.slotOffset, active.record)
            active.dirty = false
        }
    }

    @Synchronized
    fun flush() {
        for (desc in descriptors) {
            flushActiveSlot(desc.index)
            if (desc.lastBucketSec >= 0L && desc.lastBucketSec > (lastPersistedHeaderBucketSec[desc.index] ?: -1L)) {
                persistLastBucketHeader(desc)
            }
        }
    }

    /**
     * Writes a pre-aggregated [RingSlotRecord] directly into the archive (used by XLSX replay/import
     * to preserve exact intra-bucket min/max, tenths precision, and GPS/speed fields).
     */
    @Synchronized
    fun writeSlot(record: RingSlotRecord, archiveIndex: Int = 0) {
        val desc = descriptors.getOrNull(archiveIndex) ?: return
        flushActiveSlot(archiveIndex)
        activeSlots.remove(archiveIndex)
        val step = desc.stepSec.toLong()
        val bucketSec = (record.bucketEpochSec / step) * step
        if (desc.lastBucketSec >= 0L) {
            val oldestValidBucketSec = desc.lastBucketSec - (desc.slotCount - 1L) * step
            if (bucketSec < oldestValidBucketSec) return
        }
        clearSkippedSlotsIfAdvancing(desc, bucketSec)
        val slotIdx = ((bucketSec / step) % desc.slotCount).toInt()
        val slotOffset = desc.dataOffsetBytes.toLong() + slotIdx.toLong() * SLOT_SIZE_BYTES
        val normalized = if (record.bucketEpochSec == bucketSec) record else record.copy(bucketEpochSec = bucketSec)
        writeSlotAtOffset(slotOffset, normalized)
        updateLastBucketIfNewer(desc, bucketSec, forcePersistHeader = false)
    }

    private fun mergeSampleIntoSlot(
        bucketSec: Long,
        existing: RingSlotRecord?,
        sample: RawSampleInput
    ): RingSlotRecord {
        val tempX10 = (sample.tempC * 10.0f).roundToInt().coerceIn(-32768, 32767)
        val humX10 = (sample.humidityPct * 10.0f).roundToInt().coerceIn(0, 1000)
        val pm25X10 = (sample.pm25Ugm3 * 10).coerceIn(0, 65535)
        val pm10X10 = (sample.pm10Ugm3 * 10).coerceIn(0, 65535)
        val speedX100 = sample.speedMps?.let { (it * 100.0f).roundToInt().coerceIn(0, 65534) } ?: SENTINEL_UINT16
        val accX10 = sample.gpsAccuracyM?.let { (it * 10.0f).roundToInt().coerceIn(0, 65534) } ?: SENTINEL_UINT16

        return if (existing != null && existing.bucketEpochSec == bucketSec && existing.sampleCount > 0) {
            val oldN = existing.sampleCount
            val newN = (oldN + 1).coerceAtMost(65535)
            fun avg(oldVal: Int, newVal: Int): Int = ((oldVal.toLong() * oldN + newVal) / newN).toInt()

            val mergedSpeed = when {
                sample.knownPlaceId > 0 -> SENTINEL_UINT16
                speedX100 != SENTINEL_UINT16 && existing.speedMpsX100 != SENTINEL_UINT16 ->
                    avg(existing.speedMpsX100, speedX100)
                speedX100 != SENTINEL_UINT16 -> speedX100
                else -> existing.speedMpsX100
            }
            val existingWasStepEstimated =
                existing.speedMpsX100 != SENTINEL_UINT16 &&
                    existing.speedMpsX100 > 0 &&
                    existing.gpsAccuracyMX10 == SENTINEL_UINT16
            val mergedAcc = when {
                sample.knownPlaceId > 0 -> SENTINEL_UINT16
                speedX100 != SENTINEL_UINT16 && accX10 == SENTINEL_UINT16 &&
                    (existing.speedMpsX100 == SENTINEL_UINT16 || speedX100 >= existing.speedMpsX100) ->
                    // Step-estimated speed supersedes weak/absent GPS accuracy in the same 15s bucket
                    SENTINEL_UINT16
                existingWasStepEstimated && accX10 != SENTINEL_UINT16 &&
                    (speedX100 == SENTINEL_UINT16 || speedX100 < 25) ->
                    // Do not let a trailing stationary GPS sample overwrite step-derived bucket attribution
                    SENTINEL_UINT16
                accX10 != SENTINEL_UINT16 && existing.gpsAccuracyMX10 != SENTINEL_UINT16 ->
                    avg(existing.gpsAccuracyMX10, accX10)
                accX10 != SENTINEL_UINT16 -> accX10
                else -> existing.gpsAccuracyMX10
            }

            RingSlotRecord(
                bucketEpochSec = bucketSec,
                sampleCount = newN,
                knownPlaceId = sample.knownPlaceId,
                co2PpmMean = avg(existing.co2PpmMean, sample.co2Ppm),
                co2PpmMin = min(existing.co2PpmMin, sample.co2Ppm),
                co2PpmMax = max(existing.co2PpmMax, sample.co2Ppm),
                pm25MeanX10 = avg(existing.pm25MeanX10, pm25X10),
                pm25Max = max(existing.pm25Max, sample.pm25Ugm3),
                pm10MeanX10 = avg(existing.pm10MeanX10, pm10X10),
                pm10Max = max(existing.pm10Max, sample.pm10Ugm3),
                tempCMeanX10 = avg(existing.tempCMeanX10, tempX10),
                humidityMeanX10 = avg(existing.humidityMeanX10, humX10),
                batteryPctLast = sample.batteryPct.coerceIn(0, 255),
                rssiDbmLast = sample.rssiDbm.coerceIn(-128, 127),
                speedMpsX100 = mergedSpeed,
                gpsAccuracyMX10 = mergedAcc
            )
        } else {
            RingSlotRecord(
                bucketEpochSec = bucketSec,
                sampleCount = 1,
                knownPlaceId = sample.knownPlaceId,
                co2PpmMean = sample.co2Ppm.coerceIn(0, 65535),
                co2PpmMin = sample.co2Ppm.coerceIn(0, 65535),
                co2PpmMax = sample.co2Ppm.coerceIn(0, 65535),
                pm25MeanX10 = pm25X10,
                pm25Max = sample.pm25Ugm3.coerceIn(0, 65535),
                pm10MeanX10 = pm10X10,
                pm10Max = sample.pm10Ugm3.coerceIn(0, 65535),
                tempCMeanX10 = tempX10,
                humidityMeanX10 = humX10,
                batteryPctLast = sample.batteryPct.coerceIn(0, 255),
                rssiDbmLast = sample.rssiDbm.coerceIn(-128, 127),
                speedMpsX100 = speedX100,
                gpsAccuracyMX10 = accX10
            )
        }
    }

    private fun writeSampleToArchive(desc: ArchiveDescriptor, sample: RawSampleInput) {
        val step = desc.stepSec.toLong()
        val bucketSec = (sample.timestampEpochSec / step) * step

        if (desc.lastBucketSec >= 0L) {
            val oldestValidBucketSec = desc.lastBucketSec - (desc.slotCount - 1L) * step
            if (bucketSec < oldestValidBucketSec) return
        }

        val cached = activeSlots[desc.index]
        if (cached != null && cached.bucketEpochSec == bucketSec) {
            cached.record = mergeSampleIntoSlot(bucketSec, cached.record, sample)
            cached.dirty = true
            return
        }

        flushActiveSlot(desc.index)
        activeSlots.remove(desc.index)

        // 1. Advance-and-clear skipped slots if time advanced forward
        clearSkippedSlotsIfAdvancing(desc, bucketSec)

        val slotIdx = ((bucketSec / step) % desc.slotCount).toInt()
        val slotOffset = desc.dataOffsetBytes.toLong() + slotIdx.toLong() * SLOT_SIZE_BYTES
        val existing = readSlotAtOffset(slotOffset)
        if (existing != null && existing.sampleCount > 0 && existing.bucketEpochSec > bucketSec) {
            return
        }

        val updated = mergeSampleIntoSlot(bucketSec, existing, sample)
        if (bucketSec >= desc.lastBucketSec) {
            activeSlots[desc.index] = ActiveSlotBuffer(bucketSec, slotOffset, updated, dirty = true)
            updateLastBucketIfNewer(desc, bucketSec, forcePersistHeader = false)
        } else {
            writeSlotAtOffset(slotOffset, updated)
        }
    }

    @Synchronized
    fun queryRange(
        archiveIndex: Int = 0,
        startEpochSec: Long,
        endEpochSec: Long
    ): List<RingSlotRecord> {
        val desc = descriptors[archiveIndex]
        if (desc.lastBucketSec < 0L && activeSlots[archiveIndex] == null) return emptyList()
        val step = desc.stepSec.toLong()
        val alignedStart = (startEpochSec / step) * step
        val alignedEnd = (endEpochSec / step) * step
        if (alignedEnd < alignedStart) return emptyList()

        val totalRequestedSteps = ((alignedEnd - alignedStart) / step) + 1
        val results = mutableListOf<RingSlotRecord>()
        val active = activeSlots[archiveIndex]

        if (totalRequestedSteps <= desc.slotCount) {
            val startSlotIdx = Math.floorMod(alignedStart / step, desc.slotCount.toLong()).toInt()
            val steps = totalRequestedSteps.toInt()
            val firstSpan = min(steps, desc.slotCount - startSlotIdx)
            readContiguousSlots(
                desc = desc,
                startSlotIdx = startSlotIdx,
                slotCountToRead = firstSpan,
                active = active,
                expectedStartBucket = alignedStart,
                step = step,
                alignedStart = alignedStart,
                alignedEnd = alignedEnd,
                out = results
            )
            if (steps > firstSpan) {
                readContiguousSlots(
                    desc = desc,
                    startSlotIdx = 0,
                    slotCountToRead = steps - firstSpan,
                    active = active,
                    expectedStartBucket = alignedStart + firstSpan.toLong() * step,
                    step = step,
                    alignedStart = alignedStart,
                    alignedEnd = alignedEnd,
                    out = results
                )
            }
        } else {
            readContiguousSlots(
                desc = desc,
                startSlotIdx = 0,
                slotCountToRead = desc.slotCount,
                active = active,
                expectedStartBucket = null,
                step = step,
                alignedStart = alignedStart,
                alignedEnd = alignedEnd,
                out = results
            )
            results.sortBy { it.bucketEpochSec }
        }
        return results
    }

    /**
     * Scans the circular archive in 64 KB chunks (plus any dirty in-memory active slot) and
     * returns `(minBucketEpochSec, maxBucketEpochSec)` for all populated slots, or `null` if empty.
     */
    @Synchronized
    fun getPopulatedEpochBounds(archiveIndex: Int = 0): Pair<Long, Long>? {
        val desc = descriptors.getOrNull(archiveIndex) ?: return null
        val active = activeSlots[archiveIndex]
        if (desc.lastBucketSec < 0L) {
            val rec = active?.record
            return if (rec != null && rec.sampleCount > 0 && rec.bucketEpochSec > 0L) {
                rec.bucketEpochSec to rec.bucketEpochSec
            } else {
                null
            }
        }
        val totalSlots = desc.slotCount
        if (totalSlots <= 0) return null

        val chunkSlots = 2048
        val chunkBuf = ByteBuffer.allocate(min(chunkSlots, totalSlots) * SLOT_SIZE_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
        var minBucket = Long.MAX_VALUE
        var maxBucket = Long.MIN_VALUE
        var slotIdx = 0
        while (slotIdx < totalSlots) {
            val count = min(chunkSlots, totalSlots - slotIdx)
            val byteLen = count * SLOT_SIZE_BYTES
            val offsetStart = desc.dataOffsetBytes.toLong() + slotIdx.toLong() * SLOT_SIZE_BYTES
            chunkBuf.clear()
            chunkBuf.limit(byteLen)
            if (!readFullyAt(offsetStart, chunkBuf)) break
            chunkBuf.flip()
            for (i in 0 until count) {
                val basePos = i * SLOT_SIZE_BYTES
                val slotOffset = offsetStart + basePos.toLong()
                if (active != null && slotOffset == active.slotOffset) {
                    val rec = active.record
                    if (rec.sampleCount > 0 && rec.bucketEpochSec > 0L) {
                        minBucket = min(minBucket, rec.bucketEpochSec)
                        maxBucket = max(maxBucket, rec.bucketEpochSec)
                    }
                } else {
                    val sampleCount = chunkBuf.getShort(basePos + 4).toInt() and 0xFFFF
                    if (sampleCount > 0) {
                        val bucketEpochSec = chunkBuf.getInt(basePos).toLong() and 0xFFFF_FFFFL
                        if (bucketEpochSec > 0L) {
                            minBucket = min(minBucket, bucketEpochSec)
                            maxBucket = max(maxBucket, bucketEpochSec)
                        }
                    }
                }
            }
            slotIdx += count
        }
        return if (minBucket <= maxBucket) minBucket to maxBucket else null
    }

    private fun readContiguousSlots(
        desc: ArchiveDescriptor,
        startSlotIdx: Int,
        slotCountToRead: Int,
        active: ActiveSlotBuffer?,
        expectedStartBucket: Long?,
        step: Long,
        alignedStart: Long,
        alignedEnd: Long,
        out: MutableList<RingSlotRecord>
    ) {
        if (slotCountToRead <= 0) return
        val chunkSlots = 2048
        val chunkBuf = ByteBuffer.allocate(min(chunkSlots, slotCountToRead) * SLOT_SIZE_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
        var remaining = slotCountToRead
        var curSlotIdx = startSlotIdx
        var stepOffset = 0L
        while (remaining > 0) {
            val count = min(chunkSlots, remaining)
            val byteLen = count * SLOT_SIZE_BYTES
            val offsetStart = desc.dataOffsetBytes.toLong() + curSlotIdx.toLong() * SLOT_SIZE_BYTES
            chunkBuf.clear()
            chunkBuf.limit(byteLen)
            if (!readFullyAt(offsetStart, chunkBuf)) break
            chunkBuf.flip()
            for (i in 0 until count) {
                val basePos = i * SLOT_SIZE_BYTES
                val slotOffset = offsetStart + basePos.toLong()
                val expectedBucket = expectedStartBucket?.plus(stepOffset * step)
                if (active != null && slotOffset == active.slotOffset) {
                    val rec = active.record
                    if (rec.sampleCount > 0 &&
                        rec.bucketEpochSec in alignedStart..alignedEnd &&
                        (expectedBucket == null || rec.bucketEpochSec == expectedBucket)
                    ) {
                        out.add(rec)
                    }
                    chunkBuf.position(basePos + SLOT_SIZE_BYTES)
                } else {
                    val slotBucket = chunkBuf.getInt(basePos).toLong() and 0xFFFF_FFFFL
                    val sampleCount = chunkBuf.getShort(basePos + 4).toInt() and 0xFFFF
                    if (sampleCount > 0 &&
                        slotBucket in alignedStart..alignedEnd &&
                        (expectedBucket == null || slotBucket == expectedBucket)
                    ) {
                        chunkBuf.position(basePos)
                        out.add(decodeSlotFromBuffer(chunkBuf))
                    } else {
                        chunkBuf.position(basePos + SLOT_SIZE_BYTES)
                    }
                }
                stepOffset++
            }
            curSlotIdx += count
            remaining -= count
        }
    }

    /**
     * Marks stationary slots within `[startEpochSec, endEpochSec]` as belonging to `knownPlaceId`
     * and clears their speed/GPS accuracy to `SENTINEL_UINT16` (`null`) when a user registers
     * their current Wi-Fi network as a Known Place during an indoor session.
     */
    @Synchronized
    fun markStationaryRangeAsKnownPlace(
        startEpochSec: Long,
        endEpochSec: Long,
        knownPlaceId: Int
    ) {
        if (knownPlaceId <= 0 || endEpochSec < startEpochSec) return
        flush()
        activeSlots.clear()
        for (desc in descriptors) {
            val step = desc.stepSec.toLong()
            val alignedStart = (startEpochSec / step) * step
            val alignedEnd = (endEpochSec / step) * step
            var bucket = alignedStart
            while (bucket <= alignedEnd) {
                val slotIdx = ((bucket / step) % desc.slotCount).toInt()
                val offset = desc.dataOffsetBytes.toLong() + slotIdx.toLong() * SLOT_SIZE_BYTES
                val slot = readSlotAtOffset(offset)
                if (slot != null && slot.sampleCount > 0 && slot.bucketEpochSec == bucket) {
                    val spd = slot.speedMps
                    if (spd == null || spd < 1.0f) {
                        writeSlotAtOffset(
                            offset,
                            slot.copy(
                                knownPlaceId = knownPlaceId,
                                speedMpsX100 = SENTINEL_UINT16,
                                gpsAccuracyMX10 = SENTINEL_UINT16
                            )
                        )
                    }
                }
                bucket += step
            }
        }
    }

    /**
     * Clears `knownPlaceId` back to `0` across all archives within `[startEpochSec, endEpochSec]`
     * for slots that occurred during a confirmed field excursion.
     */
    @Synchronized
    fun clearKnownPlaceInRange(
        startEpochSec: Long,
        endEpochSec: Long
    ) {
        if (endEpochSec < startEpochSec) return
        flush()
        activeSlots.clear()
        for (desc in descriptors) {
            val step = desc.stepSec.toLong()
            val alignedStart = (startEpochSec / step) * step
            val alignedEnd = (endEpochSec / step) * step
            var bucket = alignedStart
            while (bucket <= alignedEnd) {
                val slotIdx = ((bucket / step) % desc.slotCount).toInt()
                val offset = desc.dataOffsetBytes.toLong() + slotIdx.toLong() * SLOT_SIZE_BYTES
                val slot = readSlotAtOffset(offset)
                if (slot != null && slot.sampleCount > 0 && slot.bucketEpochSec == bucket && slot.knownPlaceId != 0) {
                    writeSlotAtOffset(offset, slot.copy(knownPlaceId = 0))
                }
                bucket += step
            }
        }
    }

    /**
     * Extracts raw Archive 0 slots within `[startEpochSec, endEpochSec]` into an immutable
     * pinned binary blob (`AQL2` when [PinnedSliceCodec.ENABLE_AQL2_WRITES] is enabled,
     * otherwise legacy `AQLP`) for indefinite pinned retention (`PINNED_SLICE_DATA`).
     */
    @Synchronized
    fun extractPinnedBlob(startEpochSec: Long, endEpochSec: Long): ByteArray {
        val slots = queryRange(0, startEpochSec, endEpochSec)
        return encodePinnedBlob(slots)
    }

    fun getArchiveDescriptor(index: Int): ArchiveDescriptor = descriptors[index]

    fun getArchiveWindowSec(archiveIndex: Int = 0): Long =
        descriptors[archiveIndex].let { it.stepSec.toLong() * it.slotCount.toLong() }

    private fun readSlotAtOffset(offset: Long): RingSlotRecord? {
        val buf = ByteBuffer.allocate(SLOT_SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val n = channel.read(buf, offset)
        if (n < SLOT_SIZE_BYTES) return null
        buf.flip()
        return decodeSlotFromBuffer(buf)
    }

    private fun writeSlotAtOffset(offset: Long, record: RingSlotRecord) {
        val buf = ByteBuffer.allocate(SLOT_SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        encodeSlotToBuffer(buf, record)
        buf.flip()
        channel.write(buf, offset)
    }

    @Synchronized
    override fun close() {
        runCatching { flush() }
        raf.close()
    }

    companion object {
        const val MAGIC_HEADER = "AQLRING1"
        const val MAGIC_PINNED = "AQLP"
        const val FORMAT_VERSION = 1
        const val HEADER_SIZE = 64
        const val ARCHIVE_DESC_SIZE = 32
        const val SLOT_SIZE_BYTES = 32
        const val SENTINEL_UINT16 = 0xFFFF
        const val HEADER_PERSIST_INTERVAL_SEC = 300L
        private val MAGIC_PREFIX_BYTES = "AQLRING".toByteArray(Charsets.US_ASCII)
        private const val FORMAT_HEADER_PROBE_BYTES = 16
        private const val MAX_SANE_ARCHIVE_COUNT = 16

        data class IncompatibleRingHeader(
            val formatVersion: Int,
            val isUnsupportedLayout: Boolean = false,
            val stepSec: Int? = null,
            val slotCount: Int? = null,
            val slotSizeBytes: Int? = null
        )

        /**
         * Reads the `.aqlring` format version directly from the first 16 bytes on disk without
         * opening the file read-write or re-initializing it. Recognizes both bumped `version`
         * fields under `"AQLRING1"` and future magic suffixes `"AQLRING2"`..`"AQLRING9"`.
         * Returns `null` when the file is absent, truncated, or does not have an `AQLRING` header.
         */
        fun readOnDiskFormatVersion(ringFile: File): Int? {
            if (!ringFile.isFile || ringFile.length() < FORMAT_HEADER_PROBE_BYTES) return null
            return try {
                val header = ByteArray(FORMAT_HEADER_PROBE_BYTES)
                FileInputStream(ringFile).use { input ->
                    var offset = 0
                    while (offset < header.size) {
                        val read = input.read(header, offset, header.size - offset)
                        if (read <= 0) return null
                        offset += read
                    }
                }
                for (i in MAGIC_PREFIX_BYTES.indices) {
                    if (header[i] != MAGIC_PREFIX_BYTES[i]) return null
                }
                val magicDigit = header[7].toInt().toChar()
                val headerVersion = ByteBuffer.wrap(header, 8, 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .int
                when {
                    magicDigit == '1' -> headerVersion.takeIf { it >= 1 }
                    magicDigit in '2'..'9' -> {
                        val magicVersion = magicDigit - '0'
                        maxOf(
                            magicVersion,
                            if (headerVersion > FORMAT_VERSION) headerVersion else FORMAT_VERSION + 1
                        )
                    }
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Returns the on-disk `.aqlring` format version when it exceeds [FORMAT_VERSION], or
         * `null` when the file is absent, corrupted/empty, or supported by this build.
         */
        fun findUnsupportedNewerFormatVersion(ringFile: File): Int? {
            val version = readOnDiskFormatVersion(ringFile) ?: return null
            return version.takeIf { it > FORMAT_VERSION }
        }

        /**
         * Probes [ringFile] read-only for either a newer `.aqlring` format version or a valid
         * `AQLRING1` header whose Archive 0 geometry (`stepSec`, `slotCount`, `slotSizeBytes`)
         * differs from [expectedArchives] (so a future longer/re-stepped ring under version 1
         * is preserved rather than wiped by [initializeNewFile]). Legacy multi-archive files
         * whose Archive 0 matches [expectedArchives] still return `null` so in-place migration
         * continues to work, and truncated/zeroed headers return `null` so corrupt files heal.
         */
        fun findIncompatibleRingHeader(
            ringFile: File,
            expectedArchives: List<ArchiveSpec> = DEFAULT_ARCHIVES
        ): IncompatibleRingHeader? {
            val newerVersion = findUnsupportedNewerFormatVersion(ringFile)
            if (newerVersion != null) {
                return IncompatibleRingHeader(
                    formatVersion = newerVersion,
                    isUnsupportedLayout = false
                )
            }
            val expected0 = expectedArchives.firstOrNull() ?: return null
            val probeSize = HEADER_SIZE + ARCHIVE_DESC_SIZE
            if (!ringFile.isFile || ringFile.length() < probeSize) return null
            return try {
                val bufBytes = ByteArray(probeSize)
                FileInputStream(ringFile).use { input ->
                    var offset = 0
                    while (offset < bufBytes.size) {
                        val read = input.read(bufBytes, offset, bufBytes.size - offset)
                        if (read <= 0) return null
                        offset += read
                    }
                }
                val buf = ByteBuffer.wrap(bufBytes).order(ByteOrder.LITTLE_ENDIAN)
                val magicBytes = ByteArray(8)
                buf.get(magicBytes)
                if (String(magicBytes, Charsets.US_ASCII) != MAGIC_HEADER) return null
                val version = buf.int
                val archiveCount = buf.int
                if (version != FORMAT_VERSION || archiveCount !in 1..MAX_SANE_ARCHIVE_COUNT) {
                    return null
                }
                buf.position(HEADER_SIZE)
                val stepSec = buf.int
                val slotCount = buf.int
                val slotSizeBytes = buf.int
                if (stepSec <= 0 || slotCount <= 0 || slotSizeBytes <= 0) return null
                if (stepSec != expected0.stepSec ||
                    slotCount != expected0.slotCount ||
                    slotSizeBytes != SLOT_SIZE_BYTES
                ) {
                    IncompatibleRingHeader(
                        formatVersion = version,
                        isUnsupportedLayout = true,
                        stepSec = stepSec,
                        slotCount = slotCount,
                        slotSizeBytes = slotSizeBytes
                    )
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
        }

        val DEFAULT_ARCHIVES = listOf(
            ArchiveSpec(stepSec = 15, slotCount = 80_640) // 14 days @ 15s
        )

        fun encodeSlotToBuffer(buf: ByteBuffer, record: RingSlotRecord) {
            buf.putInt(record.bucketEpochSec.toInt())
            buf.putShort(record.sampleCount.toShort())
            buf.putShort(record.knownPlaceId.toShort())
            buf.putShort(record.co2PpmMean.toShort())
            buf.putShort(record.co2PpmMin.toShort())
            buf.putShort(record.co2PpmMax.toShort())
            buf.putShort(record.pm25MeanX10.toShort())
            buf.putShort(record.pm25Max.toShort())
            buf.putShort(record.pm10MeanX10.toShort())
            buf.putShort(record.pm10Max.toShort())
            buf.putShort(record.tempCMeanX10.toShort())
            buf.putShort(record.humidityMeanX10.toShort())
            buf.put(record.batteryPctLast.toByte())
            buf.put(record.rssiDbmLast.toByte())
            buf.putShort(record.speedMpsX100.toShort())
            buf.putShort(record.gpsAccuracyMX10.toShort())
        }

        fun decodeSlotFromBuffer(buf: ByteBuffer): RingSlotRecord {
            val bucketEpochSec = buf.int.toLong() and 0xFFFF_FFFFL
            val sampleCount = buf.short.toInt() and 0xFFFF
            val knownPlaceId = buf.short.toInt() and 0xFFFF
            val co2Mean = buf.short.toInt() and 0xFFFF
            val co2Min = buf.short.toInt() and 0xFFFF
            val co2Max = buf.short.toInt() and 0xFFFF
            val pm25MeanX10 = buf.short.toInt() and 0xFFFF
            val pm25Max = buf.short.toInt() and 0xFFFF
            val pm10MeanX10 = buf.short.toInt() and 0xFFFF
            val pm10Max = buf.short.toInt() and 0xFFFF
            val tempCMeanX10 = buf.short.toInt() // signed int16
            val humidityMeanX10 = buf.short.toInt() and 0xFFFF
            val batteryPct = buf.get().toInt() and 0xFF
            val rssiDbm = buf.get().toInt() // signed int8
            val speedMpsX100 = buf.short.toInt() and 0xFFFF
            val gpsAccuracyMX10 = buf.short.toInt() and 0xFFFF

            return RingSlotRecord(
                bucketEpochSec = bucketEpochSec,
                sampleCount = sampleCount,
                knownPlaceId = knownPlaceId,
                co2PpmMean = co2Mean,
                co2PpmMin = co2Min,
                co2PpmMax = co2Max,
                pm25MeanX10 = pm25MeanX10,
                pm25Max = pm25Max,
                pm10MeanX10 = pm10MeanX10,
                pm10Max = pm10Max,
                tempCMeanX10 = tempCMeanX10,
                humidityMeanX10 = humidityMeanX10,
                batteryPctLast = batteryPct,
                rssiDbmLast = rssiDbm,
                speedMpsX100 = speedMpsX100,
                gpsAccuracyMX10 = gpsAccuracyMX10
            )
        }

        fun encodePinnedBlob(slots: List<RingSlotRecord>): ByteArray =
            if (PinnedSliceCodec.ENABLE_AQL2_WRITES) {
                PinnedSliceCodec.encode(slots)
            } else {
                PinnedSliceCodec.encodeLegacyAqlp(slots)
            }

        fun decodePinnedBlob(blob: ByteArray): List<RingSlotRecord> =
            PinnedSliceCodec.decode(blob)

        private data class FloatPercentiles(val p50: Float, val p95: Float, val maxVal: Float)

        private fun computeFloatPercentiles(values: FloatArray): FloatPercentiles {
            if (values.isEmpty()) return FloatPercentiles(0f, 0f, 0f)
            values.sort()
            val p50 = values[values.size / 2]
            val p95Idx = ((values.size - 1) * 0.95).toInt().coerceIn(0, values.size - 1)
            return FloatPercentiles(p50 = p50, p95 = values[p95Idx], maxVal = values.last())
        }

        fun computeSliceStats(slots: List<RingSlotRecord>, stepSec: Int = 15): SliceStatistics {
            if (slots.isEmpty()) {
                return SliceStatistics(
                    slotCount = 0, totalSamples = 0, durationSec = 0L,
                    co2Min = 0, co2Max = 0, co2Mean = 0f, co2Median = 0, co2P95 = 0,
                    minutesCo2Above1000 = 0f,
                    pm25Mean = 0f, pm25P50 = 0f, pm25P95 = 0f, pm25Max = 0,
                    pm10Mean = 0f, pm10P50 = 0f, pm10P95 = 0f, pm10Max = 0,
                    tempCMean = 0f, tempCP50 = 0f, tempCP95 = 0f, tempCMax = 0f,
                    humidityMean = 0f, humidityP50 = 0f, humidityP95 = 0f, humidityMax = 0f,
                    totalDistanceMetersEstimate = 0f
                )
            }
            var co2Min = Int.MAX_VALUE
            var co2Max = 0
            var co2Sum = 0L
            var pm25SumX10 = 0L
            var pm25Max = 0
            var pm10SumX10 = 0L
            var pm10Max = 0
            var tempCSum = 0f
            var humiditySum = 0f
            var totalSamples = 0
            var slotsAbove1000 = 0
            var distanceMeters = 0f

            val co2Values = FloatArray(slots.size)
            val pm25Values = FloatArray(slots.size)
            val pm10Values = FloatArray(slots.size)
            val tempCValues = FloatArray(slots.size)
            val humidityValues = FloatArray(slots.size)

            for ((i, s) in slots.withIndex()) {
                co2Min = min(co2Min, s.co2PpmMin)
                co2Max = max(co2Max, s.co2PpmMax)
                co2Sum += s.co2PpmMean
                co2Values[i] = s.co2PpmMean.toFloat()
                if (s.co2PpmMean >= 1000) slotsAbove1000++

                pm25SumX10 += s.pm25MeanX10
                pm25Max = max(pm25Max, s.pm25Max)
                pm25Values[i] = s.pm25Mean

                pm10SumX10 += s.pm10MeanX10
                pm10Max = max(pm10Max, s.pm10Max)
                pm10Values[i] = s.pm10Mean

                val tempC = s.tempCMean
                val hum = s.humidityPctMean
                tempCSum += tempC
                humiditySum += hum
                tempCValues[i] = tempC
                humidityValues[i] = hum

                totalSamples += s.sampleCount

                val spd = s.speedMps
                val acc = s.gpsAccuracyM
                // Only accumulate distance when GPS accuracy is reasonable (<= 50m)
                if (spd != null && (acc == null || acc <= 50.0f)) {
                    distanceMeters += spd * stepSec
                }
            }

            val co2Pct = computeFloatPercentiles(co2Values)
            val pm25Pct = computeFloatPercentiles(pm25Values)
            val pm10Pct = computeFloatPercentiles(pm10Values)
            val tempPct = computeFloatPercentiles(tempCValues)
            val humidityPct = computeFloatPercentiles(humidityValues)
            val durationSec = max(stepSec.toLong(), slots.last().bucketEpochSec - slots.first().bucketEpochSec + stepSec)

            return SliceStatistics(
                slotCount = slots.size,
                totalSamples = totalSamples,
                durationSec = durationSec,
                co2Min = if (co2Min == Int.MAX_VALUE) 0 else co2Min,
                co2Max = co2Max,
                co2Mean = co2Sum.toFloat() / slots.size,
                co2Median = co2Pct.p50.roundToInt(),
                co2P95 = co2Pct.p95.roundToInt(),
                minutesCo2Above1000 = (slotsAbove1000 * stepSec) / 60.0f,
                pm25Mean = (pm25SumX10.toFloat() / slots.size) / 10.0f,
                pm25P50 = pm25Pct.p50,
                pm25P95 = pm25Pct.p95,
                pm25Max = pm25Max,
                pm10Mean = (pm10SumX10.toFloat() / slots.size) / 10.0f,
                pm10P50 = pm10Pct.p50,
                pm10P95 = pm10Pct.p95,
                pm10Max = pm10Max,
                tempCMean = tempCSum / slots.size,
                tempCP50 = tempPct.p50,
                tempCP95 = tempPct.p95,
                tempCMax = tempPct.maxVal,
                humidityMean = humiditySum / slots.size,
                humidityP50 = humidityPct.p50,
                humidityP95 = humidityPct.p95,
                humidityMax = humidityPct.maxVal,
                totalDistanceMetersEstimate = distanceMeters
            )
        }
    }
}
