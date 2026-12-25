# Service Architecture & Guardrails (`io.github.androidaql.service`)

Collaborator module map and performance/battery/correctness guardrails for code under `app/src/main/java/io/github/androidaql/service/`.

See [`patterns.md`](patterns.md) for app-wide runtime/modularization conventions, [`ui.md`](ui.md) for UI collaborators, [`battery_benchmarking.md`](battery_benchmarking.md) for validating background power and slot coverage on real hardware, and [`docs/architecture.md`](../architecture.md) for overall package boundaries.

---

## Module Map

- `AqlCollectorService.kt` → `Service` lifecycle, foreground service type selection (`CONNECTED_DEVICE` / `LOCATION`), `LocalBinder`, power/screen `BroadcastReceiver`s, `mainHandler` watchdog and companion-presence sleep loop, telemetry ingestion pipeline, public DTOs/enums, and thin delegating contract forwarders.
- `ServicePreferences.kt` → Typed `SharedPreferences` stores for `aql_dev_keepalive`, `aql_qingping_bond` (with cached 16-byte auth token), and service keys in `aql_ui_prefs`, plus `HotUiPrefsCache` (strong-referenced `OnSharedPreferenceChangeListener`).
- `CollectorPolicies.kt` → Cross-cutting pure lifecycle, watchdog interval, excursion persistence, foreground service type, and companion-sleep policies.
- `BleScanController.kt` → BLE scan lifecycle, scan filter/mode/offloaded-batch scheduler, `BleIdentifierMode`-scoped filter specs (`REAL_ONLY` / `TEST_ONLY` / `REAL_AND_TEST`), pre-allocated `ParcelUuid` service-data extraction, single-pass batch handling, CGDN1 MiBeacon PID (`0x0C3D`) / monitor-name gating with FE95 frame-counter reset detection, and co-located pure scan policies.
- `QingpingGattProtocol.kt` → Pure-Kotlin (zero Android imports) GATT frame encoder, script sanitizer, Wi-Fi notify parser, keep-alive window policies, and session planners (`PlannedGattOp`).
- `GattSessionController.kt` → Stateful `BluetoothGatt` connection, retry/watchdog, and single-delay `Wait`-paced op runner executing `QingpingGattProtocol` plans.
- `MovementCollector.kt` → GPS (`LocationManager`) and hardware step-detector (`SensorManager`) lifecycle with co-located pure cadence/backoff policies.
- `WifiContextResolver.kt` → `ConnectivityManager` Wi-Fi callback, SSID/BSSID resolution, known-place matching, background-restriction tracking, and co-located pure Wi-Fi policies.
- `ServiceNotificationManager.kt` → Foreground status, air-quality alert, manual-trip-stop, restricted-Wi-Fi, resume-required, and companion-link notification builders/posters with cached `NotificationManager` and co-located pure notification policies.
- Lazy dev/demo harnesses → `DemoReplayAndSeeder.kt` (demo telemetry stream, XLSX replay, demo database/calendar seeders) and `DevCommandHandler.kt` (`ACTION_DEV_COMMAND` intent router and path-confined file resolution).
- Companion & system entrypoints → `CompanionDeviceHelper.kt`, `AqlCompanionDeviceService.kt`, `AqlAutoStartReceiver.kt`, `AlertActionReceiver.kt`.

---

## Service Performance & Correctness Guardrails

- **Screen-off structural notification fast path:** Before formatting status notification body strings, check `ServiceNotificationManager.hasStructuralStatusNotificationChange(...)` when `!isScreenInteractive` and skip both formatting and `NotificationManager.notify()` on metric-only ticks. Every `NotificationManager.notify()` call acquires a ≈ 250–550 ms `NotificationManagerService:post:<pkg>` partial wakelock billed directly to the app UID; on `v0.5.3` (measured on Pixel 6a in Deep Doze), un-gated screen-off updates fired ≈ 417/h (2,533 posts / 11m 53s wakelock = 45.9 mAh over 6.08 h, ≈ 94% of attributed app drain). Structural gating reduces that wakelock to 0 ms in Deep Doze.
- **Zero-`HashMap` BLE extraction, batch deduplication & Doze resilience:** Read telemetry and `0xFE95` service-data payloads with `ScanRecord.getServiceData(...)` using pre-allocated `ParcelUuid` instances on the hot path instead of iterating `record.serviceData` maps (`record.serviceData?.keys` is only read on the 15s-throttled non-FDCD diagnostic logging branch). Deduplicate identical per-MAC frames in a single pass inside `onBatchScanResults()`, keep batch-packet timestamp clamping at 10 min (`DEFAULT_BATCH_PACKET_MAX_AGE_MS`) with non-destructive rate-limited `flushPendingBatchIfStale()` flushes scaled to `maxOf(45 s, activeReportDelayMs + 30 s)` so Deep Doze alarm deferrals do not leave artificial 15s slot gaps or trigger premature scan restarts, keep **`Balanced`** at `10 s` offloaded batching while allowing **`Battery Saver`** to extend to `60 s` whenever GPS is inactive (`!isLocationActive`) with matching `bleFreshnessGraceSec` in `ExcursionStateMachine.onTimerTick()`, gate `COMPANION_WAKE_BOOST_WINDOW_MS` to cold/idle wakes (`CollectorPolicies.shouldApplyCompanionWakeBoost(...)`) because `CompanionDeviceManager` can fire repeated `onDeviceAppeared` callbacks (≈ 78/h observed) while the monitor is already actively heard, and keep scan-mode/filter reconfiguration via `syncBleScanModeIfNeeded()` rate-limited by `MIN_SCAN_MODE_SWITCH_INTERVAL_MS` (`10s`).
- **Hot-path preference, formatter & log gating:** Read `developerModeEnabled`, `demoDataEnabled`, and `screenshotAutomationActive` from `HotUiPrefsCache` (held via a strong listener field unregistered in `onDestroy()`, while `AUTO_OFFLINE_SETUP` is persisted in `aql_dev_keepalive`), reuse cached `DateTimeFormatter` and `NotificationManager` instances, and skip raw-frame log formatting when `!developerModeEnabled && !hasBoundUiClients`.
- **Single-delay GATT waits:** Schedule GATT pauses with a single `PlannedGattOp.Wait(durationMs)` `Handler.postDelayed` timer instead of chained 320 ms empty-lambda ticks.
- **Side-effect-free snapshot & sensor reads:** Read `ExcursionStateMachine.currentEffectiveBleMode()` and `stateMachine.currentState` in `buildSnapshot()` and `refreshStepSensorRegistration()` rather than calling `onTimerTick()` without `applyStateTransition()`, so excursion close transitions are never silently swallowed.
- **Lazy dev/demo isolation:** Keep `DemoReplayAndSeeder` and `DevCommandHandler` lazily allocated on first dev/demo action; production paths (including `importExcursionFromXlsx(..., timeShiftToNow = false)`) must never instantiate them.
