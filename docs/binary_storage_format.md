# Binary Ring-Buffer Storage Format Specification (`.aqlring`)

## 1. Overview & Design Goals
`AirSlice` stores continuous environmental and scalar movement time-series data in a constant-size, circular binary file (`.aqlring`), inspired by RRDtool and Graphite Whisper.

* **Strictly Bounded Disk Footprint:** Each monitored device is allocated a single `.aqlring` file of **2,580,576 bytes (~2.58 MB)** covering a 14-day rolling window at 15-second resolution.
* **`O(1)` Inline Consolidation & Gap Clearing:** Writing a sample updates Archive 0 (15s) in-place via `java.nio.channels.FileChannel` without background compaction or SQLite WAL/VACUUM overhead.
* **Endianness:** All multi-byte integers are stored in **Little-Endian** (`ByteOrder.LITTLE_ENDIAN`) format.

---

## 2. File Layout Summary

| Byte Offset Range | Size (Bytes) | Section |
| :--- | :--- | :--- |
| `0 .. 63` | `64` | **File Header** (`AQLRING1` magic, version, device metadata) |
| `64 .. 95` | `32` (`1 × 32`) | **Archive Descriptor Table** (1 archive × 32 bytes) |
| `96 .. 2,580,575` | `2,580,480` | **Archive 0 Slots:** `80,640` slots × `32` bytes (`15s` step, `14d` retention) |

---

## 3. Header & Archive Descriptor Layout

### 3.1 File Header (`64` bytes at offset `0`)
| Offset | Type | Field Name | Description |
| :--- | :--- | :--- | :--- |
| `0..7` | `char[8]` | `magic` | ASCII `"AQLRING1"` (`0x41 0x51 0x4C 0x52 0x49 0x4E 0x47 0x31`) |
| `8..11` | `uint32` | `version` | Format version (`1`) |
| `12..15` | `uint32` | `archive_count` | Number of archives (`1`) |
| `16..23` | `int64` | `device_id` | Internal monitor device ID |
| `24..31` | `int64` | `created_epoch_ms` | File creation timestamp (UTC epoch milliseconds) |
| `32..63` | `uint8[32]` | `reserved` | Zero-filled reserved bytes |

### 3.2 Archive Descriptor (`32` bytes per archive, starting at offset `64`)
| Relative Offset | Type | Field Name | Description |
| :--- | :--- | :--- | :--- |
| `+0..3` | `uint32` | `step_sec` | Bucket width in seconds (`15`) |
| `+4..7` | `uint32` | `slot_count` | Number of slots in ring (`80640`) |
| `+8..11` | `uint32` | `slot_size_bytes` | Bytes per slot (`32`) |
| `+12..15` | `uint32` | `data_offset_bytes` | Absolute byte offset in file where Slot `0` begins (`96`) |
| `+16..23` | `int64` | `last_bucket_sec` | Aligned epoch seconds of most recently written slot (`-1` if never written) |
| `+24..31` | `int64` | `reserved` | Zero-filled reserved bytes |

---

## 4. Slot Binary Record Layout (`32` bytes per slot)

For a given timestamp `ts_sec` (in UTC epoch seconds) and archive parameters `(step_sec, slot_count, data_offset_bytes)`:
* **Aligned Bucket Timestamp:** `bucket_sec = ts_sec - (ts_sec % step_sec)`
* **Slot Index:** `slot_index = ((ts_sec / step_sec) % slot_count)`
* **Byte Offset:** `byte_offset = data_offset_bytes + (slot_index * 32)`

| Relative Offset | Type | Field Name | Units / Scaling | Sentinel / Empty Value |
| :--- | :--- | :--- | :--- | :--- |
| `+0..3` | `uint32` | `bucket_epoch_sec` | UTC epoch seconds | `0` when slot is empty/cleared |
| `+4..5` | `uint16` | `sample_count` | Count of raw frames merged in slot | `0` indicates invalid/gap slot |
| `+6..7` | `uint16` | `known_place_id` | `0` = Field Excursion; `>0` = `KNOWN_PLACE.id` | `0` |
| `+8..9` | `uint16` | `co2_ppm_mean` | CO₂ mean (`ppm`) | `0` |
| `+10..11` | `uint16` | `co2_ppm_min` | CO₂ minimum (`ppm`) | `0` |
| `+12..13` | `uint16` | `co2_ppm_max` | CO₂ maximum (`ppm`) | `0` |
| `+14..15` | `uint16` | `pm25_mean_x10` | PM2.5 mean in `0.1 µg/m³` (`val / 10.0`) | `0` |
| `+16..17` | `uint16` | `pm25_max` | PM2.5 peak in `1 µg/m³` | `0` |
| `+18..19` | `uint16` | `pm10_mean_x10` | PM10 mean in `0.1 µg/m³` (`val / 10.0`) | `0` |
| `+20..21` | `uint16` | `pm10_max` | PM10 peak in `1 µg/m³` | `0` |
| `+22..23` | `int16` | `temp_c_mean_x10` | Temperature mean in `0.1 °C` (`val / 10.0`) | `0` |
| `+24..25` | `uint16` | `humidity_mean_x10` | Relative humidity mean in `0.1%` (`val / 10.0`) | `0` |
| `+26` | `uint8` | `battery_pct_last` | Battery level (`0..100%`) | `255` (`0xFF`) if unknown |
| `+27` | `int8` | `rssi_dbm_last` | Signed BLE RSSI (`dBm`, e.g., `-65`) | `-128` (`0x80`) if unknown |
| `+28..29` | `uint16` | `speed_mps_x100` | Movement speed in `0.01 m/s` (`val / 100.0`) | `65535` (`0xFFFF`) when GPS off |
| `+30..31` | `uint16` | `gps_accuracy_m_x10` | GPS horizontal accuracy in `0.1 m` (`val / 10.0`) | `65535` (`0xFFFF`) when GPS off |

---

## 5. Write, Consolidation & Gap-Clearing Algorithm

When a sample arrives at `ts_sec`, the writer updates Archive 0 (`step_sec = 15`, `slot_count = 80,640`):
1. Compute `bucket_sec = (ts_sec / step_sec) * step_sec`.
2. **Advance-and-Clear Skipped Slots:**
   * If `last_bucket_sec >= 0` and `bucket_sec > last_bucket_sec`:
     * Let `steps_elapsed = (bucket_sec - last_bucket_sec) / step_sec`.
     * If `steps_elapsed >= slot_count`, zero-fill the entire archive data region (`slot_count * 32` bytes).
     * Otherwise, for each skipped step `k` in `1 .. steps_elapsed`, zero out the 32-byte slot at `((last_bucket_sec / step_sec + k) % slot_count)`.
3. **In-Slot Running Consolidation (`bucket_sec == existingSlot.bucket_epoch_sec` and `existingSlot.sample_count > 0`):**
   * `new_count = old_count + 1`
   * `mean_new = round((mean_old * old_count + sample_val) / new_count)`
   * `min_new = min(min_old, sample_val)`
   * `max_new = max(max_old, sample_val)`
4. **First Sample in Slot (`existingSlot.sample_count == 0` or `existingSlot.bucket_epoch_sec != bucket_sec`):**
   * Initialize `sample_count = 1`, `mean = min = max = sample_val`.
5. Update `last_bucket_sec = max(last_bucket_sec, bucket_sec)` in the Archive Descriptor.

---

## 6. Pinned Trip Binary Payload Format (`PINNED_SLICE_DATA`)

When an excursion (trip) is pinned (`is_pinned = true`), imported, or carved, the Archive 0 slots covering `[start_ts_sec, end_ts_sec]` are frozen into `pinned_slice_data.raw_samples_payload` (`PinnedSliceCodec`) so the live `.aqlring` circular buffer can wrap indefinitely while maximizing pinned history inside Android Auto Backup's 25 MB cloud quota.

### 6.1 Compressed Chunked Format (`AQL2`, Staged Rollout)

> **Rollout Gate (`PinnedSliceCodec.ENABLE_AQL2_WRITES`):** In the `0.6.x` read-ready release (`ENABLE_AQL2_WRITES = false`), `PinnedSliceCodec` transparently decodes both `AQL2` and legacy `AQLP` (so `0.7.0` backups restore safely onto `0.6.x`), while newly written and trimmed payloads continue emitting legacy `AQLP` and automatic compaction stays off. Enabling `ENABLE_AQL2_WRITES = true` in `0.7.0` switches new writes to `AQL2` and activates one-shot background `AQLP → AQL2` compaction (`MetadataDatabase.startLegacyPinnedCompactionIfNeeded()`, compressing off the main thread per excursion with optimistic concurrency guards before commit, and running `VACUUM` afterward only when SQLite `auto_vacuum` is not `FULL`).

The lossless chunked **`AQL2`** container (little-endian) splits slots into indexed chunks (default `1,024` slots ≈ 4.3 hours per chunk) and caps individual SQLite row blobs near `512 KiB` so multi-week archives stay well below Android's 2 MB `CursorWindow` row limit.

#### Header (`16` bytes at offset `0`)
| Offset | Type | Field Name | Description |
| :--- | :--- | :--- | :--- |
| `0..3` | `char[4]` | `magic` | ASCII `"AQL2"` (`0x41 0x51 0x4C 0x32`) |
| `4` | `uint8` | `version` | Format version (`1`) |
| `5` | `uint8` | `codec` | `1` = Domain Residuals + Modular ZigZag Byte-Transpose + Raw DEFLATE; `0` = Raw slots |
| `6..7` | `uint16` | `chunk_max_slots` | Maximum slots per chunk (`1024`) |
| `8..11` | `uint32` | `total_slot_count` | Total slots across all chunks (enables `O(1)` header-only count reads) |
| `12..15` | `uint32` | `chunk_count` | Number of chunks (`0` when empty) |

#### Chunk Index Table (`chunk_count × 16` bytes, starting at offset `16`)
| Relative Offset | Type | Field Name | Description |
| :--- | :--- | :--- | :--- |
| `+0..3` | `uint32` | `first_bucket_sec` | Minimum `bucket_epoch_sec` in chunk |
| `+4..7` | `uint32` | `last_bucket_sec` | Maximum `bucket_epoch_sec` in chunk |
| `+8..9` | `uint16` | `slot_count` | Number of slots in chunk (`1..chunk_max_slots`) |
| `+10..11` | `uint16` | `flags` | Bit `0`: `1` = compressed (`codec = 1`), `0` = raw `slot_count × 32` fallback |
| `+12..15` | `uint32` | `payload_bytes` | Byte length of chunk payload in the data section |

#### Chunk Payload Encoding (`flags & 1 != 0`)
Each compressed chunk transforms its `N = slot_count` records into an exact `N × 32`-byte buffer of `32` sequential byte-planes (`plane[p][i]` at `p × N + i`), then compresses it with raw DEFLATE (`java.util.zip.Deflater`, `nowrap = true`, default level 6). If the deflated payload is not strictly smaller than `N × 32`, the chunk falls back to raw Section 4 records (`flags = 0`).

* **Planes `0..3` (`bucket_epoch_sec`, `uint32`):** Slot `0` raw little-endian; slot `i > 0` uses 32-bit ZigZag of modular `(ts[i] - ts[i-1] - 15)`.
* **Planes `4..29` (`13 × 16-bit` channels, low-byte plane followed by high-byte plane):**
  * Temporal modular 16-bit delta + ZigZag (`i = 0` raw): `sample_count` (`4..5`), `known_place_id` (`6..7`), `co2_ppm_mean` (`8..9`), `pm25_mean_x10` (`14..15`), `temp_c_mean_x10` (`22..23`), `humidity_mean_x10` (`24..25`), `speed_mps_x100` (`26..27`), `gps_accuracy_m_x10` (`28..29`).
  * Cross-channel modular 16-bit residual + ZigZag (every slot): `co2_ppm_mean - co2_ppm_min` (`10..11`), `co2_ppm_max - co2_ppm_mean` (`12..13`), `pm25_max - (pm25_mean_x10 / 10)` (`16..17`), `pm10_mean_x10 - pm25_mean_x10` (`18..19`), `pm10_max - (pm10_mean_x10 / 10)` (`20..21`).
* **Planes `30..31` (`2 × 8-bit` channels):** Temporal modular 8-bit delta + ZigZag (`i = 0` raw) for `battery_pct_last` (`30`) and `rssi_dbm_last` (`31`).

Because chunks are independently indexed and store sequential byte lengths, range queries (`PinnedSliceCodec.decodeRange`) skip non-overlapping chunks without decompressing them, and boundary trims (`PinnedSliceCodec.trimRange`) drop out-of-range chunks and copy untouched interior chunks verbatim while re-encoding at most the partial boundary chunk(s). Both `AQL2` and Phase-1 `AQLP` trim outputs pass through `encodeRowBlobs` so individual SQLite row blobs stay bounded near `512 KiB`.

#### Unreadable / Future-Version Payload Preservation
Readers distinguish a valid empty blob (`0` slots) from an unreadable blob (unknown magic, unsupported `version`/`codec`, invalid chunk index, or a chunk that fails exact inflation):
* **Display & export (`decode`, `decodeRange`):** Lenient—skips a damaged chunk so remaining readable chunks of the trip still display.
* **Mutating paths (`setExcursionPinned`, `trimExcursionBoundary`, startup pin refresh, legacy compaction):** Strict (`inspectHeader`, `decodeStrict`, `trimRange` → `Unreadable`). Unreadable payloads are preserved untouched by pin refresh, re-pinning, and compaction; `trimExcursionBoundary` aborts atomically in one transaction when a retained boundary row is unreadable (preserving trip/slice bounds and rows), while rows wholly outside a trimmed span or trips explicitly deleted/unpinned by the user after confirmation may still be removed. `isExcursionOutsideRingWindow` treats unreadable rows as outside-ring so unpinning always requires permanent-delete confirmation. *(Note: adjacent/contained trip merging in `coalesceMicroExcursionsAndRestoreRingPlaceIds` is a pre-existing path tracked separately for re-parenting pinned rows before deleting the merged trip.)*

### 6.2 Legacy Uncompressed Format (`AQLP`, Active Writer in `0.6.x` / Read-Compatible in `0.7.0+`)

Legacy blobs begin with an 8-byte header (`magic = "AQLP"`, `uint32 slot_count`) followed by `slot_count × 32` raw bytes using the identical Section 4 slot layout (split across multiple `pinned_slice_data` rows near `512 KiB` if a multi-week span would otherwise approach Android's `CursorWindow` ceiling). `PinnedSliceCodec.decode` / `AqlRingBufferStore.decodePinnedBlob` decode both `AQLP` and `AQL2` transparently, and once `ENABLE_AQL2_WRITES = true` (`0.7.0+`), `MetadataDatabase.compactLegacyPinnedBlobs()` opportunistically upgrades legacy `AQLP` rows in-place to `AQL2` (running `VACUUM` afterward only if SQLite `auto_vacuum` is not `FULL`).
