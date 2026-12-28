# Requirements Specification: Portable Qingping Air Monitor Lite (`CGDN1`) Logger

Product requirements, behavioral state rules, data model, UI/UX workflows, and privacy contracts for **`AirSlice: CO2 & PM2.5 Air Log`** (`net.dyfis.androidaql`).

For the codebase package layout, runtime boundaries, and manifest configuration, see [`docs/architecture.md`](architecture.md); for module-level refactoring patterns and performance/benchmarking guardrails, see [`docs/implementation/patterns.md`](implementation/patterns.md).

---

## 1. Purpose & Core Value Proposition
An offline-first Android application designed to collect, analyze, and export environmental data (CO₂, PM2.5, PM10, Temperature, Humidity) from a **Qingping Air Monitor Lite (`CGDN1`)** or **BTHome v2 (`0xFCD2`)** monitor with first-class support for **portability and advocacy**:
1. **Cloud-Free Portable Recording & 5-Second Offline Setup:** Collects direct BLE telemetry without vendor accounts, MQTT brokers, or internet permissions, and automatically completes offline `0x88` setup on unconfigured `CGDN1` hardware in ~5 seconds so the monitor restores its normal OLED screen and streams continuous passive broadcasts.
2. **Home vs. Field Context Awareness:** Automatically distinguishes stationary monitoring at user-defined **Saved Wi-Fi Places** (pausing GPS) from portable trips using BLE presence, Saved Wi-Fi detection, GPS displacement, and hardware step-cadence sensing.
3. **Retrospective Session Slicing & Long-Term History:** Records continuously into a fixed-size 14-day ring buffer (`≈ 2.58 MB`), lets users inspect synchronized 3-pane Air Quality / Microclimate / Mobility charts to split and label segments (`Bus`, `Waiting Room`, `Exam Room`, etc.), rolls completed local calendar days into environmental-only `daily_summary` histograms, and retains pinned trips and notes indefinitely.
4. **Battery-Friendly Auto-Resume & Strict Privacy by Default:** Uses `CompanionDeviceManager` presence observation and battery scan profiles so background logging sleeps cleanly when the monitor is away, never requires Location permission for Bluetooth-only use, and discards raw GPS coordinates and step counts in memory.

---

## 2. System State Machine & Privacy-Preserving Telemetry

Location and movement collection is **strictly gated on active BLE presence** of the monitor. If the user leaves home *without* the monitor, the app never logs location or movement.

```mermaid
stateDiagram-v2
    [*] --> IDLE_OUT_OF_RANGE

    IDLE_OUT_OF_RANGE --> STATIONARY_KNOWN_AP : "BLE Packet Seen + (Known Wi-Fi AP OR No Saved Places OR Wi-Fi Identity Unavailable)"
    IDLE_OUT_OF_RANGE --> FIELD_EXCURSION_ACTIVE : "BLE Packet Seen + (Wi-Fi Disconnected or Non-Saved AP) + Known Places Configured"

    STATIONARY_KNOWN_AP --> FIELD_EXCURSION_ACTIVE : "Known Wi-Fi Lost Past Auto-Trip Delay (+ BLE Confirmation) OR Manual Trip Start"
    FIELD_EXCURSION_ACTIVE --> STATIONARY_KNOWN_AP : "Known Wi-Fi AP Re-acquired OR OS Restricts Bg Wi-Fi (Closes Auto-Trip)"

    FIELD_EXCURSION_ACTIVE --> FIELD_EXCURSION_SIGNAL_PAUSED : "No BLE Packet for > T_gps_pause (90s) (Pause GPS, Keep Trip Open)"
    FIELD_EXCURSION_SIGNAL_PAUSED --> FIELD_EXCURSION_ACTIVE : "BLE Packet Seen (Resume GPS & Steps in Same Trip)"
    FIELD_EXCURSION_SIGNAL_PAUSED --> STATIONARY_KNOWN_AP : "Known Wi-Fi AP Re-acquired OR OS Restricts Bg Wi-Fi (Closes Auto-Trip)"
    FIELD_EXCURSION_SIGNAL_PAUSED --> IDLE_OUT_OF_RANGE : "No BLE Packet for > T_excursion_close (45m) (Closes Trip)"

    STATIONARY_KNOWN_AP --> IDLE_OUT_OF_RANGE : "No BLE Packet for > T_gps_pause (90s)"
```

### 2.1 Timeout Thresholds, Auto-Trip Delay & Wi-Fi Access Gating
To handle real-world RF occlusion (for example, carrying the monitor inside a backpack or stepping briefly into another room) and home Wi-Fi lingering down the sidewalk without either missing elevators or creating phantom excursions:
* **Auto-Trip Delay (`wifiLossDebounceSec`, default `30s`; configurable `0s` / `15s` / `30s` / `60s`):**
  * When `Known Wi-Fi` drops while BLE packets continue to arrive, `ExcursionStateMachine` holds in `STATIONARY_KNOWN_AP` without activating GPS until `wifiLossDebounceSec` has elapsed *and* a confirming BLE packet arrives at or after `lostSince + wifiLossDebounceSec`.
  * Once confirmed, the newly created excursion's `start_epoch_sec` is back-dated to `lostSince` so the exit walk is captured cleanly. Setting `0s` starts auto-trips immediately on Wi-Fi loss (useful for apartments with elevators and hallways). **`🚶 Start Trip Manually`** always bypasses the debounce immediately.
* **`T_gps_pause` (`90 seconds` default):** How quickly GPS location sensing and step sensing stop after the last received monitor BLE packet, protecting battery and privacy if the user walks away from the monitor.
* **`T_excursion_close` (`45 minutes` fixed default in `ExcursionStateMachine`):** How long an ongoing `EXCURSION` stays open in `FIELD_EXCURSION_SIGNAL_PAUSED` waiting for BLE packets to resume before closing cleanly at `last_ble_packet_epoch_sec` (unless closed earlier by reconnecting to a Saved Wi-Fi Place or ending manually).
* **Untouched Micro-Excursion Blip Cleanup (`< 180s` / `< 3` slots after `90s` grace):** After an auto-recorded trip closes, a `90`-second coalesce window allows micro-gaps to merge. If an unpinned, non-manual, untouched auto-trip (default title, no trip notes, single unlabeled slice with no slice notes, no timeline notes) lasts under **3 minutes (`< 180s`)** or contains fewer than **3 distinct 15-second slots**, `MetadataDatabase.coalesceMicroExcursionsAndRestoreRingPlaceIds()` deletes the excursion record without clearing its Archive 0 slots (leaving existing slot tags untouched), whereas kept excursions ensure `known_place_id = 0` via `clearKnownPlaceInRange()`.
* **Background Wi-Fi Identity Gating (`WifiIdentityAccessState`):**
  * Auto-trips only start when `wifiIdentityAccessState == AVAILABLE` (requiring at least one Saved Place configured and readable Wi-Fi identity).
  * Under `TRANSIENT_UNKNOWN` or `RESTRICTED_BY_OS` (when Android redacts Wi-Fi SSID/BSSID in the background because Background Location is not granted), auto-trip starts are suppressed; if the OS begins restricting Wi-Fi identity while an auto-trip is active, `ExcursionStateMachine` closes the auto-trip immediately (`closedAutoTripDueToRestrictedWifi`) rather than risking GPS capture at a Saved Place, posting an actionable remediation notification. Manual trips remain unaffected and instead prompt cleanly when a Saved Place is observed.

### 2.2 State Definitions
| State | Entry Condition | Active Sensors / Collectors | Location / Privacy Behavior |
| :--- | :--- | :--- | :--- |
| **`IDLE_OUT_OF_RANGE`** | No BLE packet within `T_gps_pause` (from Stationary) or `T_excursion_close` (from Excursion). | Hardware-filtered BLE scan (`0xFDCD`, `0xFCD2`, `0xFE95`, device name `"Qingping Air Monitor Lite"`, and seen MACs). | **GPS & Step Sensors Off.** Zero samples logged; may enter companion idle sleep when linked. |
| **`STATIONARY_KNOWN_AP`** | Monitor BLE packet seen within `T_gps_pause` AND connected/at a **Saved Wi-Fi Place** (or no Saved Places configured / Wi-Fi identity restricted / inside `Auto-Trip Delay`). | BLE advertisement parser (`QingpingBleParser` + `QingpingFrameAssembler`). | **GPS & Step Sensors Off.** Ring slots tagged with `known_place_id` (e.g., *"Home"*) or `0` if unassociated. |
| **`FIELD_EXCURSION_ACTIVE`** | Monitor BLE packet seen within `T_gps_pause` AND ((Wi-Fi disconnected or connected to a non-saved AP) past `Auto-Trip Delay` with `KNOWN_PLACE` configured, OR manual trip active). | BLE parser + Android `LocationManager` + `GpsMovementFilter` + `SensorManager` (`StepMovementEstimator`). | **Scalar Movement Only:** Logs fused `speed_mps` and (when GPS is active) `horizontal_accuracy_m`. Raw `lat`/`lon` and step counts are immediately discarded in RAM. |
| **`FIELD_EXCURSION_SIGNAL_PAUSED`** | Inside an active trip, but no monitor BLE packet seen for `> T_gps_pause` (and `≤ T_excursion_close`). | BLE scan waiting for monitor signal to return. | **GPS & Step Sensors Paused.** Open `EXCURSION` stays alive so returning to the monitor resumes the same trip seamlessly. |

### 2.3 Uncertainty-Gated Cumulative Anchor Filter (`GpsMovementFilter`)
To prevent stationary GPS jitter (e.g., while sitting in a waiting room) from logging false velocity spikes without ignoring real walking whose per-sample steps are smaller than the horizontal inaccuracy radius:
* **Why Naive Sample-to-Sample Suppression Fails:** At a normal walking pace (`1.3 m/s`) with a `5 s` GPS update interval, each consecutive fix is only `≈ 6.5 m` apart. Under typical urban GPS accuracy (`σ ≈ 12–18 m`), every single step is smaller than `σ`, so suppressing individual steps where `dist(P_t, P_{t-1}) ≤ σ_t` would zero out 100% of real walking.
* **Cumulative Anchor Deadband with Breakout (`GpsMovementFilter`):**
  1. Maintains an in-memory reference **Anchor Fix** `(P_anchor, t_anchor, σ_anchor)` strictly in volatile RAM (wiped immediately when GPS stops).
  2. For each new fix `(P_t, t, σ_t)`, computes the cumulative displacement from the anchor `d_anchor = haversine(P_anchor, P_t)` and the combined two-fix horizontal uncertainty radius:
     $$R_{\text{noise}} = \max\left(R_{\text{min}}, \alpha \sqrt{\sigma_{\text{anchor}}^2 + \sigma_t^2}\right)$$
     where `R_min = 6 m` and `α = 1.0` under normal lock (`σ ≤ 50 m`) or `α = 1.35` in weak-GPS indoor/urban-canyon zones (`σ > 50 m`).
  3. **Inside Uncertainty Circle (`d_anchor ≤ R_noise`):** Movement is suppressed (`speed_mps = 0`, `delta_distance_m = 0`). If the new fix has a tighter horizontal accuracy (`σ_t < σ_anchor`), the anchor position and accuracy tighten without resetting `t_anchor`.
  4. **Cumulative Breakout (`d_anchor > R_noise`):** Once cumulative movement exits the uncertainty circle (even across multiple walking steps), the anchor advances to `(P_t, t, σ_t)` and credits the displacement over `Δt = t - t_anchor` (subtracting `sqrt(σ_anchor² + σ_t²)` when accuracy is degraded `> 25 m` so urban-canyon multipath jumps do not inflate speed).

### 2.4 Step-Cadence Movement Estimation (`StepMovementEstimator`)
When `ACTIVITY_RECOGNITION` permission is granted during `FIELD_EXCURSION_ACTIVE`, `MovementCollector` registers `Sensor.TYPE_STEP_DETECTOR` (falling back to `Sensor.TYPE_STEP_COUNTER`) to maintain a sliding 10-second step-cadence speed estimate alongside GPS:
* Requires at least `3` steps within `10s` (`staleTimeoutMs = 4s`) before confirming walking speed (`0.4`–`4.5 m/s` bounded by cadence-derived stride length), preventing single jolts from logging phantom movement.
* **Accuracy-Gated Fusion:** When GPS accuracy is healthy (`≤ 50m`), speed takes `max(gpsSpeedMps, stepSpeedMps)` so vehicles preserve full velocity while meandering walks keep true pace. When GPS is weak (`> 50m`) or absent—or when running in Bluetooth + Steps mode without Location permission—confirmed step cadence provides indoor/urban-canyon speed and discards raw step events in RAM.

---

## 3. Storage Architecture & Data Model

### 3.1 Hybrid Storage Strategy: Binary Ring Buffers + SQLite Metadata (`DB_VERSION = 4`)
Using SQLite for continuous 10–15 second time-series ingestion (`~5,760` buckets/day) introduces unnecessary B-tree fragmentation and `VACUUM` churn. Instead, the storage layer separates **fixed-size circular time-series storage** from **relational metadata**:

1. **Constant-Size Circular Time-Series Store (`.aqlring` Binary Ring Buffer):**
   * Pre-allocated binary file using fixed-width 32-byte binary slots accessed via `FileChannel` / `RandomAccessFile` (see [`docs/binary_storage_format.md`](binary_storage_format.md) for the exact byte layout).
   * **Inline Slot Update on Write:** Consolidation (`mean`, `min`, `max`, `sample_count`) into each 15-second bucket happens in `O(1)` in-place.
   * **Constant Disk Footprint:** `80,640 slots × 32 bytes + 96 bytes header/descriptor = 2,580,576 bytes` (`≈ 2.58 MB`).
2. **Pinned Excursion Archive ("Freeze on Pin", `AQL2` / legacy `AQLP`):**
   * When a user sets `is_pinned = true` (or imports/carves a trip), the Archive 0 slots covering `[start_epoch_sec, end_epoch_sec]` (deduplicated by `bucket_epoch_sec`) are frozen into `pinned_slice_data` using the lossless chunked compressed `AQL2` format (`PinnedSliceCodec`: 1,024-slot indexed chunks with domain residuals, modular ZigZag byte-plane transpose, and raw DEFLATE; `ENABLE_AQL2_WRITES = true` in `0.7.0+`) so Archive 0 can wrap indefinitely while fitting far more pinned history within Android Auto Backup's 25 MB quota. Legacy uncompressed `AQLP` blobs remain transparently readable (including chunked reads for pre-split >2 MB rows) and are compacted off-thread on startup (`startLegacyPinnedCompactionIfNeeded`, optimistically guarded per excursion and paired with transactional multi-row reads so concurrent reads/edits never conflict). Any pinned row with an unsupported version/codec or corrupt chunk is preserved untouched by startup coalesce, re-pinning, and compaction, blocks destructive trimming with an explicit error toast, and triggers the permanent-delete confirmation if unpinned.
3. **SQLite Metadata & Long-Term Daily Environmental Summaries (`daily_summary`):**
   * Stores `monitor_device`, `known_place`, `known_wifi_network`, `segment_preset`, `excursion`, `session_slice`, `timeline_note`, `pinned_slice_data`, and `daily_summary` (`DB_VERSION = 4`).
   * `daily_summary` stores strictly environmental per-day aggregate stats (`mean`, `p50`, `p95`, `max`, `peak_8h`) and versioned (`AH` v1) 9-bin distribution histograms (`co2_hist_blob`, `pm25_hist_blob`) lazily rolled up from completed days in `.aqlring`—with **zero** GPS, movement speed, Wi-Fi, or Saved Place identifiers. Users can clear `daily_summary` anytime via **⚙️ Settings → Clear Daily Summaries**.

```mermaid
erDiagram
    MONITOR_DEVICE ||--|| AQL_RING_BUFFER : "writes O(1) continuous stream"
    MONITOR_DEVICE ||--o{ EXCURSION : "recorded for"
    EXCURSION ||--o{ TIMELINE_NOTE : "timestamp-matched (no FK)"
    KNOWN_PLACE ||--o{ KNOWN_WIFI_NETWORK : "matched by 1..N networks"
    KNOWN_PLACE ||--o{ AQL_RING_BUFFER : "known_place_id slot tag"
    EXCURSION ||--o{ SESSION_SLICE : "contains"
    EXCURSION ||--o{ PINNED_SLICE_DATA : "freezes AQL2/AQLP slots"
    MONITOR_DEVICE ||--o{ DAILY_SUMMARY : "aggregates completed days"

    MONITOR_DEVICE {
        long id PK
        string mac_address UK "BLE MAC / Identifier"
        string model_code "e.g. CGDN1 or BTHOME_V2"
        string nickname "e.g. Portable Monitor"
        boolean is_active_portable
    }

    KNOWN_PLACE {
        int id PK "uint16 ID stored in ring slot"
        string label "e.g. Home, Second Home, Office"
    }

    KNOWN_WIFI_NETWORK {
        long id PK
        int known_place_id FK
        string ssid
        string bssid_list "Optional comma-separated (CSV) list of seen mesh BSSIDs"
    }

    SEGMENT_PRESET {
        long id PK
        string label "e.g. Bus, Train / L, Waiting Room"
        string icon_emoji "e.g. bus, hospital emoji"
        int sort_order
    }

    AQL_RING_BUFFER {
        uint32 bucket_epoch_sec "Aligned 15s epoch timestamp"
        uint16 sample_count "0 = empty or gap-cleared slot"
        uint16 known_place_id "0 = Field/Unassociated, >0 = Known Place"
        uint16 co2_ppm_mean "Also co2_ppm_min, co2_ppm_max"
        uint16 pm25_mean_x10 "Also pm25_max, pm10_mean_x10, pm10_max"
        int16 temp_c_mean_x10 "0.1 C fixed point"
        uint16 humidity_mean_x10 "0.1 pct fixed point"
        uint8 battery_pct_last "255 if unknown"
        int8 rssi_dbm_last "-128 if unknown"
        uint16 speed_mps_x100 "0.01 m/s; 65535 when unset"
        uint16 gps_accuracy_m_x10 "0.1 m; 65535 when GPS off"
    }

    EXCURSION {
        long id PK
        long device_id FK
        long start_epoch_sec
        long end_epoch_sec "NULL while ongoing"
        boolean is_pinned "Freezes slots in pinned_slice_data"
        string title
        string notes
        boolean is_manual "Exempt from micro-trip auto-discard"
    }

    SESSION_SLICE {
        long id PK
        long excursion_id FK
        long start_epoch_sec
        long end_epoch_sec
        boolean include_in_export
        string label "From preset or free-text"
        string notes
    }

    TIMELINE_NOTE {
        long id PK
        long timestamp_epoch_sec "Timestamp-anchored point note"
        string text "Custom text or Marker"
        long created_epoch_sec
    }

    PINNED_SLICE_DATA {
        long id PK
        long excursion_id FK
        long slice_id "Optional slice reference"
        long start_epoch_sec
        long end_epoch_sec
        blob raw_samples_payload "AQL2 chunked compressed (or legacy AQLP) slots"
    }

    DAILY_SUMMARY {
        long device_id PK
        string local_date PK "YYYY-MM-DD"
        long recorded_sec
        int slot_count
        int hist_version "1 = AH v1 9-bin histograms"
        blob co2_hist_blob
        blob pm25_hist_blob
    }
```

### 3.2 Multi-Pane Slicing UI Requirements (AQ + Temp/Humidity + Mobility/Context)
* **Synchronized 3-Pane Time Axis (`DualPaneSlicerView`):**
  * **Pane 1 — Upper (Air Quality, 42% height):** Plots CO₂ (`ppm`, blue) and **PM2.5 (`µg/m³`, purple, enabled by default)** on a dual scale with a `1000 ppm` dashed reference threshold.
  * **Pane 2 — Middle (Microclimate, 29% height):** Plots **Temperature (orange)** and **Relative Humidity (%, cyan)** with unit-aware headers (`°F` or `°C`), surfacing indoor/outdoor and HVAC transitions even indoors.
  * **Pane 3 — Lower (Mobility & Context, 29% height):** Plots scalar movement speed (`m/s`) color-coded by source—green GPS speed curve (`speedMps != null`) and **amber step-cadence speed curve** with a subtle step band when driven by `StepMovementEstimator` (`gps_accuracy_m == null` with speed present)—alongside a shaded red weak-GPS band (`gps_accuracy_m > 50m`, legend `Green=GPS • Amber=Steps • Red=Weak`) and a slate **"🏠 GPS Off (Saved Place)"** / **"GPS Off"** band when movement sensing is disabled.
  * **Header Headroom & Inline Cursor Callouts:** Each pane reserves a `14dp` top header band. Scrubbing or tapping draws a vertical cursor line with a **floating timestamp pill** and **inline color-coded value badges** directly beside curve intersections with collision avoidance.
  * **Telemetry Dropout & Interpolation Visualization (Configurable Grace Period):**
    * Configurable **Chart Gap Grace** (`30s`, `45s` default, `90s`, `3m` in **⚙️ Settings → Advanced**): intervals `Δt ≤ T_dropout_grace` draw solid line segments; larger gaps render a dashed bridge / missing-telemetry indicator so interpolated spans are never mistaken for continuous live measurements, with matching cursor callouts.
* **Device-Aware Temperature Unit Formatting (`TemperatureUnitFormatter`):**
  * Binary `.aqlring` storage and `.xlsx` exports always store canonical Celsius (`0.1 °C` in binary; `temp_c_mean` in `Samples`). UI cards, foreground notifications, and `DualPaneSlicerView` honor Android's Regional Preferences / locale (`°F` for US, `°C` elsewhere) with an explicit **Auto / °F / °C** override in **⚙️ Settings**.
* **Separate View vs. Edit Modes & Non-Destructive Boundary Editing:**
  * **View Mode (Default):** Hides divider drag handles (`⇔ #N`) and boundary toolbar while keeping the color-coded Segment Strip visible for clean inspection and scrubbing.
  * **Edit Mode (`✏️ Edit Trip`):** Reveals `⇔ 1|2` / `⇔ N|(N+1)` thumb pill handles on shared dividers and the **`✂️ Split` / `-1m` / `-15s` / `+15s` / `+1m`** toolbar (nudging the cursor before a divider is selected, or the selected shared boundary afterward).
  * **Live Recomputed Statistics:** Segment and trip stats (`p50`, `p95`, `Max`, `Avg`, threshold minutes, estimated distance, and sample count) recalculate directly from `.aqlring` or frozen `pinned_slice_data`.
* **Long-Trip Zoom, Pan & Overview Minimap:**
  * **Overview Minimap:** Displays whole-trip CO₂ / PM2.5 sparklines, divider ticks, note ticks, cursor line, and a draggable viewport thumb.
  * **Gestures & Auto-Scroll:** Two-finger pinch-to-zoom/pan, double-tap chart zoom toggle, double-tap Segment Strip block focus, and edge auto-scroll when dragging the cursor or a `⇔` handle near chart edges while zoomed.
  * **Viewport-Scoped Y-Axes & Quick Zoom:** Auto-scales Y-axes to visible samples above baseline floors (`400–1600 ppm` CO₂, `35 µg/m³` PM2.5, `0–28 °C`, `12 m/s` speed). Portrait shows `🔍 View` / `🔍 Zoom` quick buttons (`Full`, `1h`, `30m`, `10m`, `🎯 Seg`) and a per-card `🔍` focus button; Landscape offers compact toggles (`🔍 30m` / `🔍 10m` / `🔍 Full`, `🎯 Seg`) with zoom bounds preserved across rotation via `onSaveInstanceState`.
  * **Responsive Chrome:** `DualPaneSlicerView.BottomChromeMetrics` adapts strip, axis, and minimap heights to view dimensions; Portrait slicer height scales between `320dp` and `460dp` (`45%` of screen height).
* **Timestamped Timeline Notes & Promote-to-Split (`TIMELINE_NOTE`):**
  * **Live & Retroactive Capture:** On **Now**, the 15-minute chart follows live readings by default (`Live`) and detaches on scrub (`↩ Live` resets). **`📝 Add Note`** targets either the detached cursor (`📍 Selected` / `🕒 Now` toggle) or current time, with quick-fill chips and a `📍 Marker` default. An inline note warns when no trip covers that timestamp (meaning unpinned notes age out after 14 days). On **Trips**, **`📝 + Note`** (Portrait) / **`📝 Note`** (Landscape) drops notes at the scrubber cursor.
  * **Visual Rendering & Timestamp Binding:** Renders teal dotted lines and top-rail diamond pins; tapping a pin opens edit/delete. `MetadataDatabase.assignNotesToSlices()` binds notes to slices dynamically by timestamp without FKs.
  * **Promote to Split (`✂️ Split`):** Segment Card note rows strictly inside `(slice.start, slice.end)` (`MetadataDatabase.computeAlignedSplitForNote()`) offer **`Split & Label #N+1`** (or **`Split & Remove Marker`** / **`Split & Keep Marker`** for blank markers, or **`Split & Keep Note`** for text notes), and sync cleanly with `.xlsx` export/import.

---

## 4. Retention Policy (Fixed-Size 14-Day Ring & Trip Pinning)

### 4.1 Protection Rules (Trip-Level Pinning, Dropout Cleanup & Trimming)
* **14-Day Archive 0 Grace Window:** All auto-recorded excursions and stationary readings remain at full 15-second resolution for 14 days. Auto-recorded trips are **not** kept past 14 days unless pinned (`is_pinned = true`), and expired unpinned `timeline_note` rows outside the 14-day window are pruned unless enclosed by a pinned excursion.
* **3-Minute / `< 3`-Slot Untouched Auto-Trip Cleanup & Trip Picker Status:** To filter momentary AP dropouts, `coalesceMicroExcursionsAndRestoreRingPlaceIds()` automatically discards closed, unpinned, non-manual, untouched auto-trips under `180s` or with fewer than `3` distinct 15-second slots after a `90s` grace period without clearing their Archive 0 slots (while kept excursions clear `known_place_id` to `0` across their span). Trip Picker rows show duration and lifecycle state (`• 42m • ⏳ 12d`, `• ⏳ <1d`, `• Live (12m)`, or `• 📌 Pinned`).
* **30-Minute Saved Place Backfill:** When a user newly creates or links a Saved Wi-Fi Place, `AqlCollectorService.backfillNewlySavedKnownPlace()` tags up to 30 minutes of immediately preceding non-excursion stationary slots with that `known_place_id`.
* **Whole-Trip Pinning & Boundary Trimming:**
  1. Toggling `is_pinned = true` (from `⏳ 14d • 📌 Pin`, **Manage Trip**, or the notification **`Bookmark Trip`** button) freezes Archive 0 slots into `pinned_slice_data`. Trips carved via **`🗓️ 14d Window`** and imported trips default to pinned, and renaming an auto-trip pre-selects pinning. Unpinning a trip whose slots have already rotated out of Archive 0 confirms permanent deletion.
  2. Dropping unwanted leading/trailing legs via **`🗑️ Drop #1`** / **`🗑️ Drop #N`** trims `[start_epoch_sec, end_epoch_sec]` and refreshes `pinned_slice_data` atomically in one transaction (aborting with a toast if a required pinned payload is unreadable/from a newer format version so neither trip bounds nor samples are lost).
* **Long-Term Daily Environmental Summaries (`daily_summary`):** Completed local days are rolled into SQLite at startup, midnight sample crossover, or when opening **History** and retained indefinitely until cleared via **⚙️ Settings → Clear Daily Summaries**.

### 4.2 Fixed Archive Tier
| Archive Tier | Step Size | Retention Horizon | Slot Count | Purpose |
| :--- | :--- | :--- | :--- | :--- |
| **Archive 0 (High-Res)** | **15 sec** | **14 days** | `80,640` | Full-resolution window for retrospective slicing and recent monitoring. |

### 4.3 Gap Handling (Advance-and-Clear)
When the monitor is off or out of range, Archive 0 maps timestamps via `slot_index = (timestamp_sec / step_sec) % slot_count`. Before writing at `bucket_sec`, any skipped intermediate slots since `last_bucket_sec` are zeroed (`sample_count = 0`) so stale data from 14 days prior can never resurface.

---

## 5. Advocacy Export & Import

### 5.1 Self-Contained Multi-Sheet XLSX Export & Import
To support spreadsheets, desktop advocacy reports, and cross-device trip backup/restore, `XlsxExporter` and `XlsxImporter` read/write 4-sheet OOXML `.xlsx` workbooks (`Trip`, `Segments`, `Notes`, `Samples`) conforming to [`docs/xlsx_export_schema.md`](xlsx_export_schema.md):

| Sheet | Contents |
| :--- | :--- |
| **`Trip`** | Key–value metadata (`schema_version`, `export_scope`, `excursion_id`, `excursion_title`, `excursion_notes`, start/end ISO & epoch timestamps, `is_pinned`, `is_manual`, `device_mac`, `device_nickname`, `resolution_sec`) |
| **`Segments`** | Contiguous `session_slice` table (`segment_index`, `slice_id`, ISO/epoch bounds, `duration_sec`, `label`, `notes`, `include_in_export`, `sample_count`, `co2_ppm_mean`, `co2_ppm_max`, `pm25_ugm3_mean`) |
| **`Notes`** | Timestamped `timeline_note` rows (`note_id`, ISO/epoch timestamp, `text`, `created_epoch_sec`, enclosing 1-based `segment_index`) |
| **`Samples`** | Chronological 15-second telemetry (`timestamp_iso8601`, `timestamp_epoch_sec`, `resolution_sec`, `sample_count`, `context_state`, `known_place_label`, `slice_id`, `slice_label`, CO₂ mean/min/max, PM2.5/PM10 mean/max, `temp_c_mean`, `humidity_pct_mean`, `battery_pct`, `rssi_dbm`, `speed_mps`, `gps_accuracy_m`) |

### 5.2 Visual Summary Card (Future Backlog — Unimplemented)
Planned post-MVP enhancement to render a privacy-safe PNG trip card (via standard Android Canvas without adding Compose) containing a color-coded segment timeline, per-slice CO₂/PM2.5 summary table, and custom title/date without MACs or Wi-Fi SSIDs.

---

## 6. Alerts & Lifecycle Notifications

`AlertEvaluator` manages local **CO₂**, **PM2.5**, and **Qingping Battery Low (`BATTERY_LOW`)** threshold alerts (Warning/Critical) across all active monitoring states using **stateful, in-place notifications**:
* **Persistence Window & Deterministic IDs:** Triggers after a sustained `30s` (`persistenceWindowSec`) breach on fixed per-metric IDs (`1001` CO₂, `1002` PM2.5, `1003` Battery Low).
* **In-Place Updates & Recovery:** Subsequent packets update existing alerts via `NotificationCompat.Builder.setOnlyAlertOnce(true)` showing current value, peak/minimum, sustained duration, and trend arrow (`↑` / `↓` / `→`). Recovering past `threshold ± hysteresis` (CO₂ `150 ppm`, PM2.5 `5 µg/m³`, Battery `5%`) or leaving BLE range cancels the alert automatically (`onOutOfRange()`).
* **Implicit Snooze on Dismissal:** Swiping away an active alert records user acknowledgement via `AlertActionReceiver` until the metric recovers below hysteresis or escalates from `WARNING` to `CRITICAL`.
* **Threshold Editing:** Users can edit Warning/Critical thresholds in **⚙️ Settings → Alerts → Edit Thresholds** (applied immediately in `AlertEvaluator`). *(Per-context alert scoping, persisted custom thresholds across process restarts, and excursion signal-lost alerts are not implemented.)*

### 6.1 Trip & Background Lifecycle Notifications
`ServiceNotificationManager` also posts targeted lifecycle notifications:
* **Manual Trip Return Reminder:** When a manually started trip enters a Saved Wi-Fi Place, offers **`Back at <Place> — End manual trip?`** with a quick **`End Trip`** button (`AlertActionReceiver`).
* **Background Wi-Fi Restriction Alert:** When an active auto-trip is ended because Android redacted Wi-Fi identity without Background Location, posts **`Auto-trip ended — Background location needed`** with **`Request Background Location`**.
* **Proactive Monitor Link Prompt:** When an unlinked Qingping monitor is actively streaming (outside demo/screenshot mode), offers **`Link <Monitor> for battery savings?`** with **`Link Monitor`** and **`Don't ask again`**.
* **Reboot / App Update Resume Prompt:** If `AqlAutoStartReceiver` cannot restart the collector on `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` due to background FGS limits or missing resume prerequisites, posts **`AirSlice paused after reboot / app update`** to reopen the app cleanly.

---

## 7. BLE Wire Protocols (`Qingping` `0xFDCD` & `BTHome v2` `0xFCD2`)

`QingpingBleParser.kt` decodes passive BLE telemetry from both stock/Qingping **`0xFDCD`** broadcasts (`CGDN1` hardware IDs `0x0E` and `0x24`, plus debug test UUID `0xA050`) and **BTHome v2 (`0xFCD2`)** broadcasts (used by custom ESPHome firmware, including battery percentage when advertised; plus debug test UUID `0xA051`).

* **Qingping `0xFDCD` Payload Layout:** 8-byte header (frame control byte, product ID `0x0E`/`0x24`, reversed 6-byte MAC) followed by `(id, len, value)` TLVs:
  * `0x01` (4B): temperature (`int16_le / 10.0 °C`) & humidity (`uint16_le / 10.0 %`)
  * `0x02` (1B): battery `%` *(omitted on `0x24` FW `4.8.5` legacy 31-byte PDUs; sentinel `255`)*
  * `0x12` (4B): PM2.5 & PM10 (`uint16_le µg/m³`)
  * `0x13` (2B): CO₂ (`uint16_le ppm`; `0 ppm` NDIR warmup readings ignored until converged, and all-zero shutdown frames rejected)
* **Frame Assembly (`QingpingFrameAssembler`):** Merges split multi-packet broadcasts using a **30-second** carry-forward window so alternate/split TLVs form complete 15-second slots.
* **Stock `CGDN1` Setup & Keep-Alive Strategies (`QingpingGattProtocol` & `GattSessionController`):**
  * Empirically (see [`docs/hardware_observations.md`](hardware_observations.md)), unconfigured stock `4.8.5` units enter Setup Mode when holding the touch-bar for `~7.2 s`, with a `~10-minute` (`~603 s`) idle limit restarted by any BLE connection and a `~30-minute` (`~1,797 s`) continuous broadcast ceiling. Completing one-time offline **`0x88`** provisioning sets normal continuous passive mode while preserving the anti-burn-in OLED screen.
  * **Default — `Auto Setup` (`AUTO_OFFLINE_SETUP`):** Performs a one-shot ~5-second offline `0x88` setup on `MAC+2` whenever an unprovisioned setup-mode `CGDN1` is heard, then listens strictly passively with zero periodic GATT connections.
  * **Opt-In — `Passive Only` (`NONE_PASSIVE`):** Never initiates GATT connections (ideal for custom BTHome v2 firmware, USB hubs, or already-configured monitors).
  * **Developer Diagnostics Only:** `Always 05 09 + 24m 11 01 Window Reset` (`TIME_SYNC_0509_PLUS_24M_1101`) and `Always 05 09 Time Sync Only` (`TIME_SYNC_0509`) remain gated behind Developer Mode for hardware timing diagnostics.

---

## 8. UI/UX Requirements (Designed for Non-Technical Users)

Because end users focus on health, transit, and advocacy rather than systems engineering, the UI wraps protocol and storage details in plain-language controls.

### 8.1 Plain-Language Terminology Mapping
| Internal / Spec Concept | User-Facing UI Term |
| :--- | :--- |
| `STATIONARY_KNOWN_AP` (`known_place_id > 0`) | **"🏠 At [Place Name] • GPS Off"** |
| `EXCURSION` / `FIELD_EXCURSION_ACTIVE` | **"Trip"** / **"🚶 On a Trip"** |
| `SESSION_SLICE` | **"Segment"** |
| `is_pinned = true` | **"📌 Pinned"** / **"Retained Forever"** |
| `KNOWN_PLACE` (SSID / BSSID list) | **"Saved Wi-Fi Place"** |
| `gps_accuracy_m > 50m` | **Shaded red weak-GPS band** (`Red=Weak` in Pane 3 legend) |

### 8.2 Top-Level Navigation (3 User Tabs + Opt-In Dev Tab + Help/Settings)
```mermaid
flowchart TD
    Header["Top Bar: App Title + '❓ Help' + '⚙️ Settings'"] --> SettingsModal["Settings Dialog (Display / Places & Trips / Background Logging / Alerts / Advanced / Help & Privacy)"]
    Nav["Bottom Navigation Bar"] --> Tab1["Now (Live + Last 15m Chart)"]
    Nav --> Tab2["Trips (View / Edit 3-Pane Slicer)"]
    Nav --> Tab3["History (Calendar + Daily Histograms)"]
    Nav --> Tab4["HW Test (Shown Only When Developer Mode Enabled)"]

    Tab1 --> ContextBanner["Context Banner: '🏠 At Home • GPS Off • Qingping/BTHome' or '🚶 On a Trip'"]
    Tab1 --> LiveCard["CO₂ + PM2.5 + PM10 + Temp (°F/°C) + RH + Battery (when reported) + Movement"]
    Tab1 --> RecentGraph["Recent History (Last 15 Minutes) + '↩ Live' + '📝 Add Note'"]

    Tab2 --> OrientationCheck{"Device Orientation?"}
    OrientationCheck -->|Portrait| PortraitTrip["Trip Picker, '🗓️ 14d Window', View/Edit Toggle, 3-Pane Slicer, Zoom Row & Segment Cards"]
    OrientationCheck -->|Landscape| LandscapeTrip["Zero-Scroll 3-Pane Chart + Compact Top Bar ('Switch Trip' & Zoom Toggles; Cards & '14d Window' Hidden)"]

    Tab3 --> HistoryCal["7-Column Coverage Calendar (PM2.5 / CO₂ / Alerts x Mean / p50 / p95 / Max) + 9-Bin Histograms + '15s timeline ↗'"]

    Tab4 --> HwTrace["Persistent 5 MB JSONL Trace + Raw BLE Log + GATT Inspector + Keep-Alive Diagnostics"]
```

### 8.3 Key Screen Workflows & Settings Organization
#### A. `Now` Screen (Live Telemetry + Recent 15-Minute History)
* Displays the context status pill (with transport source badge `Qingping` or `BTHome`), stale-data countdown banner (`⚠️ OUT OF DATE • COLLECTED ... AGO`), CO₂ Hero card, secondary metrics card (`PM2.5`, `PM10`, `Temp`, `Humidity`, optional `Battery` when reported by the monitor, `Movement`), and the **Recent History (`Last 15 Minutes`)** 3-pane scrub chart (`↩ Live` snap-back button).
* Offers **`+ Save Current Wi-Fi Place (Keep GPS Off Here)`** (Create New Place or Link to Existing Place) when on an unrecognized network, **`🚶 Start Trip Manually`** / **`⏹️ End Current Trip`**, and **`📝 Add Note`**.
* **`❓ Help`** opens the in-app Help & FAQ sheet; **`⚙️ Settings`** opens the dedicated settings dialog covering **Display** (`Temperature Unit`), **Places & Trips** (`Saved Wi-Fi Places`, `Auto-Trip Delay`, `Reusable Segment Presets`), **Background Logging** (`Auto-Resume & Battery Savings`, `Background Wi-Fi & GPS Access`, `Scanning on Battery`, `Stop & Exit AirSlice`), **Alerts** (`Edit Thresholds`), **Advanced** (`Monitor Keep-Alive`, `Chart Gap Grace`, independent `Demo Data Mode` and `Developer Mode` switches), and **Help & Privacy** (`Help, FAQ & User Guides`, `Share Diagnostic Log`, `Clear Daily Summaries`).

#### B. `Trips` Screen: View vs. Edit Mode, Orientation, `14d Window`, and Segment Edit Modal
* **Portrait vs. Landscape:** Portrait displays the Trip Picker, **`🗓️ 14d Window`**, **View / Edit** toggle, **Manage Trip** / **Pin**, quick zoom buttons, the 3-pane chart, and scrollable **Segment Cards** (each showing title, span, stats, `🔍` focus button, note rows with **`✂️ Split`**, **`✏️ Edit`**, trim button **`🗑️ Drop #1`/`#N`**, and **`📤 Export XLSX`**). Landscape keeps `Switch Trip` and the clickable trip title in its compact top bar while hiding the app header, **`🗓️ 14d Window`**, the standalone Pin pill (`📌 Pin`), the `✏️` Manage button, the retention banner, the bottom zoom bar, and Segment Cards so the 3-pane chart fills the screen with zero scrolling.
* **`🗓️ 14d Window` Carve Selector (Portrait):** Picks Day (`Today` .. `-13d`), Start Time (30m steps), and Duration (`30m`–`6h`) to preview or carve a pinned excursion.
* **Edit Segment Modal (`✏️ Edit`):** Freeform Segment Label & Notes fields, Quick-Fill Preset chips, **`Merge with Next ↓`**, and **`Drop First/Last Segment`**.

#### C. `History` Calendar & Daily Histograms
* **7-Column Monthly Calendar:** Proportional bottom-up fill (`recordedSec / dayLengthSec`), top cyan cue for days still in Archive 0, alert indicator dots, `PM2.5` / `CO₂` / `Alerts` × `Mean` / `p50` / `p95` / `Max` toggles, horizontal month swipe, and inline month picker.
* **Daily Cards & Histograms:** Symmetric `PM2.5` and `CO₂` stat cards (`Mean`, `p50`, `p95`, `Max`, `Max 8h avg`, exceedance minutes), 9-bin `DailyHistogramView` charts with threshold lines, **`15s timeline ↗`** jump button into `Trips` for days inside Archive 0, and 50/50 split Tablet/Phone Landscape layouts.

#### D. Ongoing Foreground Service Notification
* Silent ongoing notification displays context-accurate titles without boilerplate:
  * **At Saved Place:** `🏠 At <Place> (GPS Off)`
  * **No Saved Place / Limited Background Wi-Fi:** `📡 Monitoring (GPS Off • No Saved Place)` or `📡 Monitoring (GPS Off • Tap to Identify Wi-Fi)`
  * **On a Trip:** `🚶 On a Trip (GPS Movement Active)`, `🚶 On a Trip (Step Sensor Active • GPS Off)`, or `🚶 On a Trip (GPS Off)` with **`Bookmark Trip`** quick action.
  * **Paused / Out of Range:** `⏸️ Trip Paused (Waiting for Monitor)` or `📡 Waiting for Qingping Monitor...` with **`Stop`** quick action when not on an active trip.
* Collapsed body shows live `CO₂ <v> ppm • PM2.5 <v> µg/m³`; expanded `DecoratedCustomViewStyle` shows `Temp • RH%` plus vertically stacked **Now**, **24h avg**, and **8h avg** sections maintained in memory via `RollingAverageTracker`.

---

## 9. Documentation Deliverables
Alongside the application code, the repository maintains:
1. [`docs/architecture.md`](architecture.md) — High-level 7-package architecture, runtime data flow, and Android process/permission boundaries.
2. [`docs/implementation/`](implementation/patterns.md) — Focused implementation guides: [`patterns.md`](implementation/patterns.md), [`ui.md`](implementation/ui.md), [`service.md`](implementation/service.md), and [`battery_benchmarking.md`](implementation/battery_benchmarking.md).
3. [`docs/binary_storage_format.md`](binary_storage_format.md) — Byte-level specification of `.aqlring` files (`AQLRING1`) and pinned trip blobs (`AQL2` and legacy `AQLP`).
4. [`docs/xlsx_export_schema.md`](xlsx_export_schema.md) — Contract for 4-sheet `.xlsx` trip export/import workbooks (`Trip`, `Segments`, `Notes`, `Samples`).
5. [`docs/hardware_observations.md`](hardware_observations.md) — Empirical `CGDN1` hardware, timer, and GATT protocol reference.
6. [`docs/RELEASE.md`](RELEASE.md) — Nix devShell, Play Store assets, release signing, and publishing workflow.

---

## 10. Android Platform, Background Power & Privacy Architecture

Built for **Android 13+ (`minSdk = 33`, `compileSdk = 37`, `targetSdk = 37`)** using zero Google Play Services (see [`docs/architecture.md`](architecture.md) for the manifest and module overview):
1. **Optional Location vs. Bluetooth-Only Mode (`BLUETOOTH_SCAN` `neverForLocation`):**
   * `AndroidManifest.xml` declares `BLUETOOTH_SCAN` with `android:usesPermissionFlags="neverForLocation"` so BLE sensor scanning works with **no Location permission** (**"Not Now (Bluetooth Only)"** in onboarding).
   * Location (`ACCESS_FINE_LOCATION` / `ACCESS_BACKGROUND_LOCATION`) is requested only for Saved Wi-Fi SSID/BSSID identification (`ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO)`) and BLE-gated `LocationManager` movement tracking during trips.
2. **`CompanionDeviceManager` Presence Observation & Idle Sleep:**
   * Pairs via MAC (when known) or `0xFDCD`, `0xFCD2`, `0xFE95`, and `"Qingping.*"` name filters (`CompanionDeviceHelper`).
   * `AqlCompanionDeviceService` wakes the collector when the linked monitor appears; after extended `IDLE_OUT_OF_RANGE` absence with no bound UI or active GATT/demo work, `AqlCollectorService` tears down its persistent foreground notification and sleeps cleanly until the monitor returns. `AqlAutoStartReceiver` handles reboot/update resume.
3. **Foreground Service Type Policy:**
   * `AqlCollectorService` requests `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE | FOREGROUND_SERVICE_TYPE_LOCATION` upfront when location permission + start-reason policy permits (so Android 14+ allows background Wi-Fi/GPS transitions later), falling back cleanly to `CONNECTED_DEVICE` alone otherwise.
4. **Battery Scan Profiles & Explicit Stop Controls:**
   * **Scanning on Battery** offers **`Battery Saver`**, **`Balanced`** *(default)*, and **`Max Samples`**, pairing `SCAN_MODE_*` tuning with hardware-offloaded BLE batching when backgrounded on battery (`10 s` in `Balanced` and during active GPS trips, extended to `60 s` in `Battery Saver` when GPS is inactive), while switching to low-latency continuous capture when plugged in or viewing live UI. Users can stop monitoring anytime via **`Stop & Exit AirSlice`** or the notification **`Stop`** action.
5. **Two-Mode BLE Collection Strategy (`BleCollectionMode`):**

   | Mode (`BleCollectionMode`) | Behavior | Primary Use Case |
   | :--- | :--- | :--- |
   | **`PERIODIC_GATT_KEEPALIVE`** *(Default via `AUTO_OFFLINE_SETUP`)* | Passively listens for `0xFDCD` and `0xFCD2` frames; when an unconfigured `CGDN1` in Setup Mode (`0x0A`/`0x8A`) is detected, executes a ~5-second offline `0x88` setup on `MAC+2`, then remains strictly passive. | Hands-free continuous logging with stock firmware and multi-hour external USB-C power banks. |
   | **`PASSIVE_ONLY`** *(Opt-In via `NONE_PASSIVE`)* | Listens passively to `0xFDCD` and `0xFCD2` frames and never initiates GATT connections. | Custom ESPHome BTHome v2 firmware, external hubs, or mains-powered passive monitoring. |
6. **Backup Restore & Incompatible-Storage Startup Guard:**
   * `AndroidManifest.xml` enables `android:allowBackup="true"` and `android:restoreAnyVersion="true"` so users rolling back from a newer release or beta still receive their Android Auto Backup instead of silently starting empty and overwriting their cloud backup.
   * Before opening SQLite or `.aqlring`, `MainActivity` and `AqlCollectorService` probe the on-disk SQLite `user_version` header and `.aqlring` format version/layout header (with an `onDowngrade` fallback for uncheckpointed WAL upgrades). When on-disk storage requires a newer app version, the app leaves all files untouched, suppresses background auto-start, and shows a blocking dialog advising the user to update AirSlice (or rejoin the beta) or clear app storage in App Info.

---

## 11. Demo Data Mode & Developer Diagnostics

Two independent switches under **⚙️ Settings → Advanced** (both off by default) separate hardware-free testing from protocol diagnostics:
1. **Demo Data Mode:** Enables synthetic 3-second `CGDN1` replay streaming (looping toggle persists across `START_STICKY` service restarts until toggled off, Demo Data Mode is disabled, or the service is explicitly stopped), **`Simulate`** / **`Stop Sim`** place toggles on Saved Wi-Fi Places in Settings, the 75-minute Downtown Chicago canned trip, and **`📂 Demo Replay XLSX (Time-Shifted)...`** in the Trip Picker so users and reviewers can explore every screen without physical hardware.
2. **Developer Mode:** Reveals the **`HW Test`** tab (raw frame log, broad vs. strict `0xFDCD` scan toggle, manual GATT inspection, and keep-alive strategy diagnostics), enables persistent JSONL trace logging (`hw_bringup_trace.jsonl`, 5 MB rolling + `.prev` rotation) shareable via **`Share Diagnostic Log`**, unlocks `DEV_COMMAND` automation (including Wi-Fi provisioning, stock-to-ESPHome HTTP OTA, and `backfill_demo_history` Calendar seeding), and exposes an anonymized Wi-Fi SSID override for clean screenshots.
