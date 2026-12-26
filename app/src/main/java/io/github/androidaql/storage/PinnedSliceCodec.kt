package io.github.androidaql.storage

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Lossless chunked binary codec (`AQL2`) for pinned excursion telemetry stored in
 * `pinned_slice_data.raw_samples_payload`, with transparent backward-compatible decoding
 * of legacy uncompressed `AQLP` blobs.
 *
 * Each chunk (default `1024` slots ≈ 4.3 hours at 15s cadence) transforms its 32-byte slots via:
 * 1. Domain-aware cross-channel residuals (`co2_min/max` relative to `co2_mean`,
 *    `pm25_max` relative to `pm25_mean_x10 / 10`, `pm10_mean_x10` relative to `pm25_mean_x10`,
 *    `pm10_max` relative to `pm10_mean_x10 / 10`) and temporal deltas (`bucket_epoch_sec`
 *    delta minus 15s, plus modular deltas for the remaining channels).
 * 2. Width-preserving ZigZag encoding into 32 byte-planes (fixed exact size `N * 32` bytes).
 * 3. Raw DEFLATE (`java.util.zip.Deflater`, native `zlib`), falling back to raw 32-byte slots
 *    for tiny/incompressible chunks so payload size never grows.
 *
 * Chunks are indexed in the blob header so range reads (`decodeRange`) decode only overlapping
 * chunks and boundary trims (`trimRange`) copy untouched interior chunks verbatim while
 * re-encoding at most the partial boundary chunk(s).
 */
object PinnedSliceCodec {

    const val MAGIC_LEGACY_AQLP = AqlRingBufferStore.MAGIC_PINNED
    const val MAGIC_AQL2 = "AQL2"
    const val FORMAT_VERSION: Int = 1
    const val CODEC_RAW: Int = 0
    const val CODEC_DOMRES_MODZZ_BTRANS_DEFLATE: Int = 1
    const val HEADER_SIZE_BYTES: Int = 16
    const val CHUNK_INDEX_ENTRY_BYTES: Int = 16
    const val CHUNK_FLAG_DEFLATED: Int = 1

    const val DEFAULT_CHUNK_MAX_SLOTS: Int = 1024
    const val DEFAULT_DEFLATE_LEVEL: Int = Deflater.DEFAULT_COMPRESSION
    const val DEFAULT_MAX_ROW_PAYLOAD_BYTES: Int = 512 * 1024

    /**
     * Two-phase rollout gate for `AQL2` writes and automatic `AQLP -> AQL2` compaction:
     * - `false` (`0.6.4` read-ready phase): decodes `AQL2` and `AQLP` transparently (with
     *   `android:restoreAnyVersion="true"` and the startup storage-version/layout guard) so a
     *   `0.7.0` Auto Backup, data-preserving downgrade, or manual database copy restores cleanly
     *   onto `0.6.4`, while new writes stay legacy `AQLP`.
     * - `true` (`0.7.0+`, active): writes compressed chunked `AQL2` blobs by default, retains
     *   `android:restoreAnyVersion="true"` with the startup storage guard, and opportunistically
     *   compacts legacy `AQLP` rows off-thread on startup.
     */
    const val ENABLE_AQL2_WRITES: Boolean = true

    private const val SLOT_SIZE = AqlRingBufferStore.SLOT_SIZE_BYTES
    private const val MAX_SAFE_DECODE_SLOTS = 2_000_000

    private data class ChunkIndexEntry(
        val firstBucketSec: Long,
        val lastBucketSec: Long,
        val slotCount: Int,
        val flags: Int,
        val payloadOffset: Int,
        val payloadBytes: Int
    )

    private data class EncodedChunk(
        val firstBucketSec: Long,
        val lastBucketSec: Long,
        val slotCount: Int,
        val flags: Int,
        val payload: ByteArray
    )

    data class EncodedRowBlob(
        val startEpochSec: Long,
        val endEpochSec: Long,
        val slotCount: Int,
        val payload: ByteArray
    )

    sealed class HeaderReadResult {
        data class Valid(val slotCount: Int) : HeaderReadResult()
        object Unreadable : HeaderReadResult()
    }

    sealed class DecodeResult {
        data class Success(val slots: List<AqlRingBufferStore.RingSlotRecord>) : DecodeResult()
        object Unreadable : DecodeResult()
    }

    sealed class TrimResult {
        data class Trimmed(val rows: List<EncodedRowBlob>) : TrimResult()
        object Empty : TrimResult()
        object Unreadable : TrimResult()
    }

    /**
     * Encodes [slots] into the legacy uncompressed `AQLP` format (retained for interoperability
     * and testing now that [ENABLE_AQL2_WRITES] is enabled in `0.7.0+`).
     */
    fun encodeLegacyAqlp(slots: List<AqlRingBufferStore.RingSlotRecord>): ByteArray {
        val buf = ByteBuffer.allocate(8 + slots.size * SLOT_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(MAGIC_LEGACY_AQLP.toByteArray(Charsets.US_ASCII))
        buf.putInt(slots.size)
        for (slot in slots) {
            AqlRingBufferStore.encodeSlotToBuffer(buf, slot)
        }
        return buf.array()
    }

    /**
     * Encodes [slots] into a single chunked `AQL2` binary blob.
     */
    fun encode(
        slots: List<AqlRingBufferStore.RingSlotRecord>,
        chunkMaxSlots: Int = DEFAULT_CHUNK_MAX_SLOTS,
        compressionLevel: Int = DEFAULT_DEFLATE_LEVEL
    ): ByteArray {
        val maxSlots = chunkMaxSlots.coerceIn(1, 0xFFFF)
        if (slots.isEmpty()) {
            return assembleAql2Blob(emptyList(), maxSlots)
        }
        val chunks = ArrayList<EncodedChunk>((slots.size + maxSlots - 1) / maxSlots)
        var start = 0
        while (start < slots.size) {
            val end = minOf(start + maxSlots, slots.size)
            chunks.add(encodeChunk(slots.subList(start, end), compressionLevel))
            start = end
        }
        return assembleAql2Blob(chunks, maxSlots)
    }

    /**
     * Encodes [slots] into one or more row blobs capped near [maxRowPayloadBytes] so multi-week
     * pinned archives stay safely below Android's 2 MB `CursorWindow` row limit.
     * Typical trips produce a single row blob.
     *
     * Uses compressed chunked `AQL2` when [writeCompressed] is true, or legacy uncompressed `AQLP`
     * when false (defaulting to [ENABLE_AQL2_WRITES]).
     */
    fun encodeRowBlobs(
        slots: List<AqlRingBufferStore.RingSlotRecord>,
        chunkMaxSlots: Int = DEFAULT_CHUNK_MAX_SLOTS,
        compressionLevel: Int = DEFAULT_DEFLATE_LEVEL,
        maxRowPayloadBytes: Int = DEFAULT_MAX_ROW_PAYLOAD_BYTES,
        writeCompressed: Boolean = ENABLE_AQL2_WRITES
    ): List<EncodedRowBlob> {
        if (slots.isEmpty()) {
            return emptyList()
        }
        if (!writeCompressed) {
            val maxSlotsPerLegacyRow = ((maxRowPayloadBytes - 8) / SLOT_SIZE).coerceAtLeast(1)
            val rows = ArrayList<EncodedRowBlob>((slots.size + maxSlotsPerLegacyRow - 1) / maxSlotsPerLegacyRow)
            var start = 0
            while (start < slots.size) {
                val end = minOf(start + maxSlotsPerLegacyRow, slots.size)
                val sub = slots.subList(start, end)
                rows.add(
                    EncodedRowBlob(
                        startEpochSec = sub.minOf { it.bucketEpochSec },
                        endEpochSec = sub.maxOf { it.bucketEpochSec },
                        slotCount = sub.size,
                        payload = encodeLegacyAqlp(sub)
                    )
                )
                start = end
            }
            return rows
        }
        val maxSlots = chunkMaxSlots.coerceIn(1, 0xFFFF)
        val chunks = ArrayList<EncodedChunk>((slots.size + maxSlots - 1) / maxSlots)
        var start = 0
        while (start < slots.size) {
            val end = minOf(start + maxSlots, slots.size)
            chunks.add(encodeChunk(slots.subList(start, end), compressionLevel))
            start = end
        }
        return partitionChunksIntoRowBlobs(chunks, maxSlots, maxRowPayloadBytes)
    }

    private fun partitionChunksIntoRowBlobs(
        chunks: List<EncodedChunk>,
        chunkMaxSlots: Int,
        maxRowPayloadBytes: Int
    ): List<EncodedRowBlob> {
        if (chunks.isEmpty()) return emptyList()
        val limitBytes = maxRowPayloadBytes.coerceAtLeast(HEADER_SIZE_BYTES + CHUNK_INDEX_ENTRY_BYTES + SLOT_SIZE)
        val rows = ArrayList<EncodedRowBlob>()
        val batch = ArrayList<EncodedChunk>()
        var batchPayloadBytes = HEADER_SIZE_BYTES
        var batchSlotCount = 0

        fun flushBatch() {
            if (batch.isEmpty()) return
            rows.add(
                EncodedRowBlob(
                    startEpochSec = batch.minOf { it.firstBucketSec },
                    endEpochSec = batch.maxOf { it.lastBucketSec },
                    slotCount = batchSlotCount,
                    payload = assembleAql2Blob(batch, chunkMaxSlots)
                )
            )
            batch.clear()
            batchPayloadBytes = HEADER_SIZE_BYTES
            batchSlotCount = 0
        }

        for (chunk in chunks) {
            val chunkFootprint = CHUNK_INDEX_ENTRY_BYTES + chunk.payload.size
            if (batch.isNotEmpty() && batchPayloadBytes + chunkFootprint > limitBytes) {
                flushBatch()
            }
            batch.add(chunk)
            batchPayloadBytes += chunkFootprint
            batchSlotCount += chunk.slotCount
        }
        flushBatch()
        return rows
    }

    /**
     * Returns true if [blob] starts with the legacy uncompressed `AQLP` magic header.
     */
    fun isLegacyAqlpBlob(blob: ByteArray): Boolean =
        blob.size >= 8 &&
            blob[0] == 'A'.code.toByte() &&
            blob[1] == 'Q'.code.toByte() &&
            blob[2] == 'L'.code.toByte() &&
            blob[3] == 'P'.code.toByte()

    /**
     * Returns true if [blob] starts with the compressed chunked `AQL2` magic header.
     */
    fun isAql2Blob(blob: ByteArray): Boolean =
        blob.size >= HEADER_SIZE_BYTES &&
            blob[0] == 'A'.code.toByte() &&
            blob[1] == 'Q'.code.toByte() &&
            blob[2] == 'L'.code.toByte() &&
            blob[3] == '2'.code.toByte()

    /**
     * Inspects an `AQL2` or legacy `AQLP` header in `O(1)` time, distinguishing a valid empty
     * payload (`Valid(0)`) from an unknown, unsupported, or corrupt payload (`Unreadable`).
     */
    fun inspectHeader(blob: ByteArray): HeaderReadResult = inspectHeader(blob, blob.size)

    /**
     * Inspects a header prefix (at least 16 bytes for `AQL2`, 8 bytes for legacy `AQLP`) and
     * full byte length without reading or decompressing the full SQLite blob.
     */
    fun inspectHeader(headerPrefix: ByteArray, totalByteLength: Int): HeaderReadResult {
        if (totalByteLength >= HEADER_SIZE_BYTES && isAql2Blob(headerPrefix)) {
            val buf = ByteBuffer.wrap(headerPrefix, 0, HEADER_SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            val version = buf.get(4).toInt() and 0xFF
            val codec = buf.get(5).toInt() and 0xFF
            if (version != FORMAT_VERSION || (codec != CODEC_RAW && codec != CODEC_DOMRES_MODZZ_BTRANS_DEFLATE)) {
                return HeaderReadResult.Unreadable
            }
            val chunkMaxSlots = buf.getShort(6).toInt() and 0xFFFF
            val totalSlots = buf.getInt(8)
            val chunkCount = buf.getInt(12)
            if (chunkMaxSlots <= 0 || totalSlots !in 0..MAX_SAFE_DECODE_SLOTS || chunkCount < 0) {
                return HeaderReadResult.Unreadable
            }
            if ((totalSlots == 0) != (chunkCount == 0)) {
                return HeaderReadResult.Unreadable
            }
            val indexEnd = HEADER_SIZE_BYTES.toLong() + chunkCount.toLong() * CHUNK_INDEX_ENTRY_BYTES.toLong()
            if (indexEnd > totalByteLength.toLong()) {
                return HeaderReadResult.Unreadable
            }
            return HeaderReadResult.Valid(totalSlots)
        }
        if (totalByteLength >= 8 && isLegacyAqlpBlob(headerPrefix)) {
            val count = ByteBuffer.wrap(headerPrefix, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (count < 0 || count > MAX_SAFE_DECODE_SLOTS) {
                return HeaderReadResult.Unreadable
            }
            // Preserve existing salvage of truncated legacy AQLP blobs.
            val maxBySize = (totalByteLength - 8) / SLOT_SIZE
            return HeaderReadResult.Valid(minOf(count, maxBySize))
        }
        return HeaderReadResult.Unreadable
    }

    /**
     * Reads the stored slot count from either an `AQL2` or legacy `AQLP` header in `O(1)` time
     * without decompressing any chunk payloads (returns `0` if unreadable).
     */
    fun readSlotCount(blob: ByteArray): Int = readSlotCountFromHeader(blob, blob.size)

    /**
     * Reads the stored slot count from a header prefix (at least 16 bytes for `AQL2`, 8 bytes for
     * legacy `AQLP`) and the full blob byte length, returning `0` if unreadable.
     */
    fun readSlotCountFromHeader(headerPrefix: ByteArray, totalByteLength: Int): Int =
        when (val res = inspectHeader(headerPrefix, totalByteLength)) {
            is HeaderReadResult.Valid -> res.slotCount
            HeaderReadResult.Unreadable -> 0
        }

    /**
     * Leniently decodes all readable slots from either an `AQL2` or legacy `AQLP` binary blob
     * (for display/export so a single damaged chunk does not hide the rest of a trip).
     */
    fun decode(blob: ByteArray): List<AqlRingBufferStore.RingSlotRecord> =
        when (val res = decodeInternal(blob, Long.MIN_VALUE, Long.MAX_VALUE, strict = false)) {
            is DecodeResult.Success -> res.slots
            DecodeResult.Unreadable -> emptyList()
        }

    /**
     * Strictly decodes all slots from an `AQL2` or legacy `AQLP` blob, returning
     * [DecodeResult.Unreadable] if the header, chunk index, or any chunk fails validation/inflation.
     * Use for any path that will replace or delete stored pinned rows.
     */
    fun decodeStrict(blob: ByteArray): DecodeResult =
        decodeInternal(blob, Long.MIN_VALUE, Long.MAX_VALUE, strict = true)

    /**
     * Leniently decodes slots whose `bucketEpochSec` lies in `[startEpochSec, endEpochSec]`.
     * For `AQL2` blobs, skips non-overlapping chunks without decompressing them.
     */
    fun decodeRange(
        blob: ByteArray,
        startEpochSec: Long,
        endEpochSec: Long
    ): List<AqlRingBufferStore.RingSlotRecord> {
        if (endEpochSec < startEpochSec) return emptyList()
        return when (val res = decodeInternal(blob, startEpochSec, endEpochSec, strict = false)) {
            is DecodeResult.Success -> res.slots
            DecodeResult.Unreadable -> emptyList()
        }
    }

    /**
     * Strictly decodes slots in `[startEpochSec, endEpochSec]`, failing with
     * [DecodeResult.Unreadable] if the container is unsupported/corrupt or any overlapping chunk
     * cannot be decoded.
     */
    fun decodeRangeStrict(
        blob: ByteArray,
        startEpochSec: Long,
        endEpochSec: Long
    ): DecodeResult {
        if (endEpochSec < startEpochSec) return DecodeResult.Success(emptyList())
        return decodeInternal(blob, startEpochSec, endEpochSec, strict = true)
    }

    private fun decodeInternal(
        blob: ByteArray,
        startEpochSec: Long,
        endEpochSec: Long,
        strict: Boolean
    ): DecodeResult {
        if (isAql2Blob(blob)) {
            return decodeAql2(blob, startEpochSec, endEpochSec, strict)
        }
        if (isLegacyAqlpBlob(blob)) {
            return decodeLegacyAqlp(blob, startEpochSec, endEpochSec)
        }
        return DecodeResult.Unreadable
    }

    /**
     * Strictly trims a single `AQL2` or legacy `AQLP` blob to `[newStartEpochSec, newEndEpochSec]`:
     * - Returns [TrimResult.Unreadable] if the blob header/index is unsupported or corrupt, or if
     *   any required chunk fails to decode (callers must abort and preserve the original row).
     * - Returns [TrimResult.Empty] if the blob is valid and no slots fall in the retained range.
     * - Returns [TrimResult.Trimmed] with one or more row blobs capped near [maxRowPayloadBytes].
     *
     * When [writeCompressed] is true and the input is `AQL2`, chunks outside the new range are
     * dropped unread, chunks strictly inside are copied verbatim, and only partial boundary chunks
     * are decoded and re-encoded. When [writeCompressed] is false (`0.6.x` read-ready phase),
     * retained slots are split via [encodeRowBlobs] into legacy `AQLP` row(s) ≤ [maxRowPayloadBytes].
     */
    fun trimRange(
        blob: ByteArray,
        newStartEpochSec: Long,
        newEndEpochSec: Long,
        compressionLevel: Int = DEFAULT_DEFLATE_LEVEL,
        writeCompressed: Boolean = ENABLE_AQL2_WRITES,
        maxRowPayloadBytes: Int = DEFAULT_MAX_ROW_PAYLOAD_BYTES
    ): TrimResult {
        if (newEndEpochSec < newStartEpochSec) return TrimResult.Empty
        if (!writeCompressed) {
            return when (val decoded = decodeRangeStrict(blob, newStartEpochSec, newEndEpochSec)) {
                DecodeResult.Unreadable -> TrimResult.Unreadable
                is DecodeResult.Success -> {
                    if (decoded.slots.isEmpty()) {
                        TrimResult.Empty
                    } else {
                        TrimResult.Trimmed(
                            encodeRowBlobs(
                                slots = decoded.slots,
                                maxRowPayloadBytes = maxRowPayloadBytes,
                                writeCompressed = false
                            )
                        )
                    }
                }
            }
        }
        if (!isAql2Blob(blob)) {
            return when (val decoded = decodeRangeStrict(blob, newStartEpochSec, newEndEpochSec)) {
                DecodeResult.Unreadable -> TrimResult.Unreadable
                is DecodeResult.Success -> {
                    if (decoded.slots.isEmpty()) {
                        TrimResult.Empty
                    } else {
                        TrimResult.Trimmed(
                            encodeRowBlobs(
                                slots = decoded.slots,
                                chunkMaxSlots = DEFAULT_CHUNK_MAX_SLOTS,
                                compressionLevel = compressionLevel,
                                maxRowPayloadBytes = maxRowPayloadBytes,
                                writeCompressed = true
                            )
                        )
                    }
                }
            }
        }

        val parsed = parseAql2Index(blob) ?: return TrimResult.Unreadable
        val (chunkMaxSlots, entries) = parsed
        if (entries.isEmpty()) return TrimResult.Empty

        val keptChunks = ArrayList<EncodedChunk>(entries.size)
        for (entry in entries) {
            if (entry.lastBucketSec < newStartEpochSec || entry.firstBucketSec > newEndEpochSec) {
                continue
            }
            if (entry.firstBucketSec >= newStartEpochSec && entry.lastBucketSec <= newEndEpochSec) {
                // Interior chunk: copy compressed payload verbatim without decoding/re-encoding.
                keptChunks.add(
                    EncodedChunk(
                        firstBucketSec = entry.firstBucketSec,
                        lastBucketSec = entry.lastBucketSec,
                        slotCount = entry.slotCount,
                        flags = entry.flags,
                        payload = blob.copyOfRange(entry.payloadOffset, entry.payloadOffset + entry.payloadBytes)
                    )
                )
            } else {
                // Partial boundary chunk: strictly decode, filter, and re-encode only this chunk.
                val decodedChunk = decodeChunkOrNull(blob, entry) ?: return TrimResult.Unreadable
                val chunkSlots = decodedChunk.filter { it.bucketEpochSec in newStartEpochSec..newEndEpochSec }
                if (chunkSlots.isNotEmpty()) {
                    keptChunks.add(encodeChunk(chunkSlots, compressionLevel))
                }
            }
        }
        if (keptChunks.isEmpty()) return TrimResult.Empty
        return TrimResult.Trimmed(partitionChunksIntoRowBlobs(keptChunks, chunkMaxSlots, maxRowPayloadBytes))
    }

    private fun decodeLegacyAqlp(
        blob: ByteArray,
        startEpochSec: Long,
        endEpochSec: Long
    ): DecodeResult {
        if (blob.size < 8 || !isLegacyAqlpBlob(blob)) return DecodeResult.Unreadable
        val buf = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(4)
        val rawCount = buf.int
        if (rawCount < 0 || rawCount > MAX_SAFE_DECODE_SLOTS) return DecodeResult.Unreadable
        val safeCount = minOf(rawCount, (blob.size - 8) / SLOT_SIZE)
        if (safeCount <= 0) return DecodeResult.Success(emptyList())
        val filterActive = startEpochSec != Long.MIN_VALUE || endEpochSec != Long.MAX_VALUE
        val out = ArrayList<AqlRingBufferStore.RingSlotRecord>(safeCount)
        for (i in 0 until safeCount) {
            if (buf.remaining() < SLOT_SIZE) break
            val rec = AqlRingBufferStore.decodeSlotFromBuffer(buf)
            if (!filterActive || rec.bucketEpochSec in startEpochSec..endEpochSec) {
                out.add(rec)
            }
        }
        return DecodeResult.Success(out)
    }

    private fun parseAql2Index(blob: ByteArray): Pair<Int, List<ChunkIndexEntry>>? {
        if (!isAql2Blob(blob)) return null
        val buf = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        val version = buf.get(4).toInt() and 0xFF
        val codec = buf.get(5).toInt() and 0xFF
        if (version != FORMAT_VERSION || (codec != CODEC_RAW && codec != CODEC_DOMRES_MODZZ_BTRANS_DEFLATE)) {
            return null
        }
        val chunkMaxSlots = buf.getShort(6).toInt() and 0xFFFF
        val totalSlots = buf.getInt(8)
        val chunkCount = buf.getInt(12)
        if (chunkMaxSlots <= 0 || totalSlots !in 0..MAX_SAFE_DECODE_SLOTS || chunkCount < 0) {
            return null
        }
        if ((totalSlots == 0) != (chunkCount == 0)) {
            return null
        }
        val dataStartLong = HEADER_SIZE_BYTES.toLong() + chunkCount.toLong() * CHUNK_INDEX_ENTRY_BYTES.toLong()
        if (dataStartLong > blob.size.toLong()) return null

        val entries = ArrayList<ChunkIndexEntry>(chunkCount)
        var payloadOffsetLong = dataStartLong
        var sumSlots = 0L
        buf.position(HEADER_SIZE_BYTES)
        for (i in 0 until chunkCount) {
            val firstBucketSec = buf.int.toLong() and 0xFFFF_FFFFL
            val lastBucketSec = buf.int.toLong() and 0xFFFF_FFFFL
            val slotCount = buf.short.toInt() and 0xFFFF
            val flags = buf.short.toInt() and 0xFFFF
            val payloadBytes = buf.int
            if (slotCount <= 0 || payloadBytes < 0) return null
            val nextOffsetLong = payloadOffsetLong + payloadBytes.toLong()
            if (nextOffsetLong > blob.size.toLong()) return null
            sumSlots += slotCount.toLong()
            if (sumSlots > MAX_SAFE_DECODE_SLOTS.toLong()) return null
            entries.add(
                ChunkIndexEntry(
                    firstBucketSec = firstBucketSec,
                    lastBucketSec = lastBucketSec,
                    slotCount = slotCount,
                    flags = flags,
                    payloadOffset = payloadOffsetLong.toInt(),
                    payloadBytes = payloadBytes
                )
            )
            payloadOffsetLong = nextOffsetLong
        }
        if (sumSlots != totalSlots.toLong()) return null
        return chunkMaxSlots to entries
    }

    private fun decodeAql2(
        blob: ByteArray,
        startEpochSec: Long,
        endEpochSec: Long,
        strict: Boolean
    ): DecodeResult {
        val parsed = parseAql2Index(blob) ?: return DecodeResult.Unreadable
        val entries = parsed.second
        if (entries.isEmpty()) return DecodeResult.Success(emptyList())
        val filterActive = startEpochSec != Long.MIN_VALUE || endEpochSec != Long.MAX_VALUE

        var estimated = 0
        for (entry in entries) {
            if (!filterActive || (entry.lastBucketSec >= startEpochSec && entry.firstBucketSec <= endEpochSec)) {
                estimated += entry.slotCount
            }
        }
        val out = ArrayList<AqlRingBufferStore.RingSlotRecord>(estimated)
        for (entry in entries) {
            if (filterActive && (entry.lastBucketSec < startEpochSec || entry.firstBucketSec > endEpochSec)) {
                continue
            }
            val chunkSlots = decodeChunkOrNull(blob, entry)
            if (chunkSlots == null) {
                if (strict) return DecodeResult.Unreadable
                continue
            }
            if (!filterActive || (entry.firstBucketSec >= startEpochSec && entry.lastBucketSec <= endEpochSec)) {
                out.addAll(chunkSlots)
            } else {
                for (slot in chunkSlots) {
                    if (slot.bucketEpochSec in startEpochSec..endEpochSec) {
                        out.add(slot)
                    }
                }
            }
        }
        return DecodeResult.Success(out)
    }

    private fun assembleAql2Blob(chunks: List<EncodedChunk>, chunkMaxSlots: Int): ByteArray {
        var totalSlots = 0
        var totalPayloadBytes = 0
        for (c in chunks) {
            totalSlots += c.slotCount
            totalPayloadBytes += c.payload.size
        }
        val totalSize = HEADER_SIZE_BYTES + chunks.size * CHUNK_INDEX_ENTRY_BYTES + totalPayloadBytes
        val out = ByteArray(totalSize)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(MAGIC_AQL2.toByteArray(Charsets.US_ASCII))
        buf.put(FORMAT_VERSION.toByte())
        buf.put(CODEC_DOMRES_MODZZ_BTRANS_DEFLATE.toByte())
        buf.putShort(chunkMaxSlots.toShort())
        buf.putInt(totalSlots)
        buf.putInt(chunks.size)
        for (c in chunks) {
            buf.putInt(c.firstBucketSec.toInt())
            buf.putInt(c.lastBucketSec.toInt())
            buf.putShort(c.slotCount.toShort())
            buf.putShort(c.flags.toShort())
            buf.putInt(c.payload.size)
        }
        for (c in chunks) {
            buf.put(c.payload)
        }
        return out
    }

    private fun encodeChunk(
        slots: List<AqlRingBufferStore.RingSlotRecord>,
        compressionLevel: Int
    ): EncodedChunk {
        val n = slots.size
        var minTs = Long.MAX_VALUE
        var maxTs = Long.MIN_VALUE
        for (s in slots) {
            if (s.bucketEpochSec < minTs) minTs = s.bucketEpochSec
            if (s.bucketEpochSec > maxTs) maxTs = s.bucketEpochSec
        }
        val transformed = transformToBytePlanes(slots)
        val deflated = deflateRaw(transformed, compressionLevel)
        val rawByteLen = n * SLOT_SIZE
        return if (deflated.size < rawByteLen) {
            EncodedChunk(
                firstBucketSec = minTs,
                lastBucketSec = maxTs,
                slotCount = n,
                flags = CHUNK_FLAG_DEFLATED,
                payload = deflated
            )
        } else {
            val rawBuf = ByteBuffer.allocate(rawByteLen).order(ByteOrder.LITTLE_ENDIAN)
            for (s in slots) {
                AqlRingBufferStore.encodeSlotToBuffer(rawBuf, s)
            }
            EncodedChunk(
                firstBucketSec = minTs,
                lastBucketSec = maxTs,
                slotCount = n,
                flags = 0,
                payload = rawBuf.array()
            )
        }
    }

    private fun decodeChunkOrNull(
        blob: ByteArray,
        entry: ChunkIndexEntry
    ): List<AqlRingBufferStore.RingSlotRecord>? {
        val n = entry.slotCount
        val expectedBytes = n * SLOT_SIZE
        if ((entry.flags and CHUNK_FLAG_DEFLATED) == 0) {
            if (entry.payloadBytes != expectedBytes) return null
            val buf = ByteBuffer.wrap(blob, entry.payloadOffset, entry.payloadBytes)
                .order(ByteOrder.LITTLE_ENDIAN)
            val out = ArrayList<AqlRingBufferStore.RingSlotRecord>(n)
            for (i in 0 until n) {
                out.add(AqlRingBufferStore.decodeSlotFromBuffer(buf))
            }
            return out
        }
        val planes = inflateRawExact(blob, entry.payloadOffset, entry.payloadBytes, expectedBytes)
            ?: return null
        return reconstructFromBytePlanes(planes, n)
    }

    /**
     * Applies Domain Residuals + Modular ZigZag encoding into 32 byte-planes of length `n`.
     * Output length is always exactly `n * 32` bytes.
     */
    private fun transformToBytePlanes(slots: List<AqlRingBufferStore.RingSlotRecord>): ByteArray {
        val n = slots.size
        val out = ByteArray(n * SLOT_SIZE)
        var prevTs = 0
        var prevSampleCount = 0
        var prevKnownPlace = 0
        var prevCo2Mean = 0
        var prevPm25Mean = 0
        var prevTemp = 0
        var prevHum = 0
        var prevSpeed = 0
        var prevGpsAcc = 0
        var prevBat = 0
        var prevRssi = 0

        for (i in 0 until n) {
            val s = slots[i]
            val ts = s.bucketEpochSec.toInt()
            val sampleCount = s.sampleCount
            val knownPlace = s.knownPlaceId
            val co2Mean = s.co2PpmMean
            val co2Min = s.co2PpmMin
            val co2Max = s.co2PpmMax
            val pm25Mean = s.pm25MeanX10
            val pm25Max = s.pm25Max
            val pm10Mean = s.pm10MeanX10
            val pm10Max = s.pm10Max
            val temp = s.tempCMeanX10
            val hum = s.humidityMeanX10
            val bat = s.batteryPctLast
            val rssi = s.rssiDbmLast
            val speed = s.speedMpsX100
            val gpsAcc = s.gpsAccuracyMX10

            // 0..3: bucket_epoch_sec (uint32)
            val encTs = if (i == 0) ts else zz32(ts - prevTs - 15)
            out[0 * n + i] = (encTs and 0xFF).toByte()
            out[1 * n + i] = ((encTs ushr 8) and 0xFF).toByte()
            out[2 * n + i] = ((encTs ushr 16) and 0xFF).toByte()
            out[3 * n + i] = ((encTs ushr 24) and 0xFF).toByte()

            // 4..29: 13 x 16-bit channels (low-byte plane, then high-byte plane)
            putU16Planes(out, n, i, 4, if (i == 0) sampleCount else zz16((sampleCount - prevSampleCount).toShort()))
            putU16Planes(out, n, i, 6, if (i == 0) knownPlace else zz16((knownPlace - prevKnownPlace).toShort()))
            putU16Planes(out, n, i, 8, if (i == 0) co2Mean else zz16((co2Mean - prevCo2Mean).toShort()))
            putU16Planes(out, n, i, 10, zz16((co2Mean - co2Min).toShort()))
            putU16Planes(out, n, i, 12, zz16((co2Max - co2Mean).toShort()))
            putU16Planes(out, n, i, 14, if (i == 0) pm25Mean else zz16((pm25Mean - prevPm25Mean).toShort()))
            putU16Planes(out, n, i, 16, zz16((pm25Max - (pm25Mean / 10)).toShort()))
            putU16Planes(out, n, i, 18, zz16((pm10Mean - pm25Mean).toShort()))
            putU16Planes(out, n, i, 20, zz16((pm10Max - (pm10Mean / 10)).toShort()))
            putU16Planes(out, n, i, 22, if (i == 0) (temp and 0xFFFF) else zz16((temp - prevTemp).toShort()))
            putU16Planes(out, n, i, 24, if (i == 0) hum else zz16((hum - prevHum).toShort()))
            putU16Planes(out, n, i, 26, if (i == 0) speed else zz16((speed - prevSpeed).toShort()))
            putU16Planes(out, n, i, 28, if (i == 0) gpsAcc else zz16((gpsAcc - prevGpsAcc).toShort()))

            // 30..31: 2 x 8-bit channels
            out[30 * n + i] = (if (i == 0) (bat and 0xFF) else zz8((bat - prevBat).toByte())).toByte()
            out[31 * n + i] = (if (i == 0) (rssi and 0xFF) else zz8((rssi - prevRssi).toByte())).toByte()

            prevTs = ts
            prevSampleCount = sampleCount
            prevKnownPlace = knownPlace
            prevCo2Mean = co2Mean
            prevPm25Mean = pm25Mean
            prevTemp = temp
            prevHum = hum
            prevSpeed = speed
            prevGpsAcc = gpsAcc
            prevBat = bat
            prevRssi = rssi
        }
        return out
    }

    private fun reconstructFromBytePlanes(
        planes: ByteArray,
        n: Int
    ): List<AqlRingBufferStore.RingSlotRecord> {
        val out = ArrayList<AqlRingBufferStore.RingSlotRecord>(n)
        var prevTs = 0
        var prevSampleCount = 0
        var prevKnownPlace = 0
        var prevCo2Mean = 0
        var prevPm25Mean = 0
        var prevTemp = 0
        var prevHum = 0
        var prevSpeed = 0
        var prevGpsAcc = 0
        var prevBat = 0
        var prevRssi = 0

        for (i in 0 until n) {
            val rawTs = (planes[0 * n + i].toInt() and 0xFF) or
                ((planes[1 * n + i].toInt() and 0xFF) shl 8) or
                ((planes[2 * n + i].toInt() and 0xFF) shl 16) or
                ((planes[3 * n + i].toInt() and 0xFF) shl 24)
            val ts = if (i == 0) rawTs else (prevTs + 15 + unzz32(rawTs))

            val u0 = getU16Planes(planes, n, i, 4)
            val u1 = getU16Planes(planes, n, i, 6)
            val u2 = getU16Planes(planes, n, i, 8)
            val u3 = getU16Planes(planes, n, i, 10)
            val u4 = getU16Planes(planes, n, i, 12)
            val u5 = getU16Planes(planes, n, i, 14)
            val u6 = getU16Planes(planes, n, i, 16)
            val u7 = getU16Planes(planes, n, i, 18)
            val u8 = getU16Planes(planes, n, i, 20)
            val u9 = getU16Planes(planes, n, i, 22)
            val u10 = getU16Planes(planes, n, i, 24)
            val u11 = getU16Planes(planes, n, i, 26)
            val u12 = getU16Planes(planes, n, i, 28)

            val sampleCount = if (i == 0) u0 else ((prevSampleCount + unzz16(u0)) and 0xFFFF)
            val knownPlace = if (i == 0) u1 else ((prevKnownPlace + unzz16(u1)) and 0xFFFF)
            val co2Mean = if (i == 0) u2 else ((prevCo2Mean + unzz16(u2)) and 0xFFFF)
            val co2Min = (co2Mean - unzz16(u3)) and 0xFFFF
            val co2Max = (co2Mean + unzz16(u4)) and 0xFFFF
            val pm25Mean = if (i == 0) u5 else ((prevPm25Mean + unzz16(u5)) and 0xFFFF)
            val pm25Max = ((pm25Mean / 10) + unzz16(u6)) and 0xFFFF
            val pm10Mean = (pm25Mean + unzz16(u7)) and 0xFFFF
            val pm10Max = ((pm10Mean / 10) + unzz16(u8)) and 0xFFFF
            val temp = if (i == 0) u9.toShort().toInt() else (prevTemp + unzz16(u9)).toShort().toInt()
            val hum = if (i == 0) u10 else ((prevHum + unzz16(u10)) and 0xFFFF)
            val speed = if (i == 0) u11 else ((prevSpeed + unzz16(u11)) and 0xFFFF)
            val gpsAcc = if (i == 0) u12 else ((prevGpsAcc + unzz16(u12)) and 0xFFFF)

            val rawBat = planes[30 * n + i].toInt() and 0xFF
            val rawRssi = planes[31 * n + i].toInt() and 0xFF
            val bat = if (i == 0) rawBat else ((prevBat + unzz8(rawBat)) and 0xFF)
            val rssi = if (i == 0) rawRssi.toByte().toInt() else (prevRssi + unzz8(rawRssi)).toByte().toInt()

            out.add(
                AqlRingBufferStore.RingSlotRecord(
                    bucketEpochSec = ts.toLong() and 0xFFFF_FFFFL,
                    sampleCount = sampleCount,
                    knownPlaceId = knownPlace,
                    co2PpmMean = co2Mean,
                    co2PpmMin = co2Min,
                    co2PpmMax = co2Max,
                    pm25MeanX10 = pm25Mean,
                    pm25Max = pm25Max,
                    pm10MeanX10 = pm10Mean,
                    pm10Max = pm10Max,
                    tempCMeanX10 = temp,
                    humidityMeanX10 = hum,
                    batteryPctLast = bat,
                    rssiDbmLast = rssi,
                    speedMpsX100 = speed,
                    gpsAccuracyMX10 = gpsAcc
                )
            )

            prevTs = ts
            prevSampleCount = sampleCount
            prevKnownPlace = knownPlace
            prevCo2Mean = co2Mean
            prevPm25Mean = pm25Mean
            prevTemp = temp
            prevHum = hum
            prevSpeed = speed
            prevGpsAcc = gpsAcc
            prevBat = bat
            prevRssi = rssi
        }
        return out
    }

    private fun putU16Planes(out: ByteArray, n: Int, i: Int, lowPlane: Int, value: Int) {
        out[lowPlane * n + i] = (value and 0xFF).toByte()
        out[(lowPlane + 1) * n + i] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun getU16Planes(planes: ByteArray, n: Int, i: Int, lowPlane: Int): Int =
        (planes[lowPlane * n + i].toInt() and 0xFF) or
            ((planes[(lowPlane + 1) * n + i].toInt() and 0xFF) shl 8)

    private fun zz32(s: Int): Int = (s shl 1) xor (s shr 31)
    private fun unzz32(z: Int): Int = (z ushr 1) xor -(z and 1)

    private fun zz16(s: Short): Int {
        val v = s.toInt()
        return ((v shl 1) xor (v shr 15)) and 0xFFFF
    }

    private fun unzz16(z: Int): Int {
        val u = z and 0xFFFF
        return ((u ushr 1) xor -(u and 1)).toShort().toInt()
    }

    private fun zz8(s: Byte): Int {
        val v = s.toInt()
        return ((v shl 1) xor (v shr 7)) and 0xFF
    }

    private fun unzz8(z: Int): Int {
        val u = z and 0xFF
        return ((u ushr 1) xor -(u and 1)).toByte().toInt()
    }

    private fun deflateRaw(input: ByteArray, level: Int): ByteArray {
        val deflater = Deflater(level, true)
        try {
            deflater.setInput(input)
            deflater.finish()
            val baos = ByteArrayOutputStream(maxOf(64, input.size / 4))
            val tmp = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(tmp)
                if (n > 0) {
                    baos.write(tmp, 0, n)
                } else if (deflater.needsInput()) {
                    break
                }
            }
            return baos.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun inflateRawExact(
        input: ByteArray,
        offset: Int,
        length: Int,
        expectedBytes: Int
    ): ByteArray? {
        val inflater = Inflater(true)
        try {
            inflater.setInput(input, offset, length)
            val out = ByteArray(expectedBytes)
            var pos = 0
            while (!inflater.finished() && pos < expectedBytes) {
                val n = inflater.inflate(out, pos, expectedBytes - pos)
                if (n > 0) {
                    pos += n
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    return null
                }
            }
            // Reject truncated streams or streams carrying extra trailing data beyond expectedBytes.
            if (pos != expectedBytes) return null
            if (!inflater.finished()) {
                val extra = ByteArray(1)
                val extraRead = inflater.inflate(extra)
                if (extraRead > 0 || !inflater.finished()) return null
            }
            return out
        } catch (_: Exception) {
            return null
        } finally {
            inflater.end()
        }
    }
}
