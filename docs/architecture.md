# AndroidAQL Software Architecture Overview

High-level overview of how **`AirSlice: CO2 & PM2.5 Air Log`** (`net.dyfis.androidaql` / `io.github.androidaql`) is organized in code.

For product behavior and feature requirements, see [`docs/requirements_spec.md`](requirements_spec.md); for coding conventions, module maps, and performance/benchmarking guardrails, see [`docs/implementation/`](implementation/patterns.md) ([`patterns.md`](implementation/patterns.md), [`ui.md`](implementation/ui.md), [`service.md`](implementation/service.md), [`battery_benchmarking.md`](implementation/battery_benchmarking.md)).

---

## 1. System Overview & Design Philosophy

`AirSlice` is an offline-first Android application (`minSdk = 33`, `compileSdk = 37`, `targetSdk = 37`) that records environmental telemetry (CO₂, PM2.5, PM10, temperature, relative humidity, and monitor battery/RSSI) from a **Qingping Air Monitor Lite (`CGDN1`)** or **BTHome v2** monitor over Bluetooth Low Energy.

Three architectural choices shape the codebase:

- **100% local & cloud-free:** The manifest requests zero `INTERNET` or network-upload permissions and includes no cloud SDKs or Google Play Services dependencies (`LocationManager` and `SensorManager` are used directly).
- **Minimal 3-dependency runtime:** Runtime libraries are limited to `androidx.appcompat`, `androidx.core:core-ktx`, and `com.google.android.material` (with R8 optimization enabled on `release` and debug-signed non-debuggable `benchmark` builds; `BuildConfig` selects real-only, test-only, or dual BLE identifiers per build type). There is no Compose, Fragment navigation, dependency-injection framework, or Coroutines/Flow runtime.
- **Pure-Kotlin domain core + thin Android shells:** Protocol decoding, state transitions, movement filtering, threshold alerts, binary ring math, daily histogram aggregation, and OOXML `.xlsx` serialization live in plain-Kotlin/JVM classes under `ble/`, `engine/`, `AqlRingBufferStore`, `DailySummaryEngine`, `export/`, and pure protocol/policy helpers in `service/` and `ui/`, while `MetadataDatabase` wraps Android `SQLiteOpenHelper` and `MainActivity` / `AqlCollectorService` act as thin OS lifecycle shells.

---

## 2. End-to-End Runtime Data Flow

```mermaid
flowchart LR
    BLE["Monitor BLE Radio (FDCD / BTHome v2)"] --> Parser["ble: QingpingBleParser & QingpingFrameAssembler"]
    Parser --> Service["service: BleScanController -> AqlCollectorService"]
    WiFi["service: WifiContextResolver (Known Place Match)"] --> Engine["engine: ExcursionStateMachine & AlertEvaluator"]
    Move["service: MovementCollector (GPS & Step Cadence)"] --> Ring["storage: AqlRingBufferStore (.aqlring)"]
    Service --> Engine
    Engine --> Service
    Service --> Ring
    Service --> DB["storage: MetadataDatabase (SQLite) & DailySummaryEngine"]
    Service -->|"LocalBinder + LiveTelemetrySnapshot"| UI["ui: MainActivity & Tab Controllers"]
    Ring --> UI
    DB --> UI
    Ring --> Export["export: XlsxExporter & XlsxImporter"]
    DB --> Export
    Export -->|"FileProvider Share/Import"| UI
```

1. **Ingress (`ble` → `service`):** `BleScanController` receives hardware-filtered/batched BLE scan results and `GattSessionController` handles offline `0x88` setup, Wi-Fi provisioning, OTA, and periodic GATT keep-alive sessions defined in `QingpingGattProtocol`. `QingpingBleParser` decodes `0xFDCD` and `0xFCD2` frames, and `QingpingFrameAssembler` merges split telemetry broadcasts.
2. **Context & state transitions (`service` → `engine`):** `WifiContextResolver` classifies whether the phone is connected to a user-saved Wi-Fi network (`KnownPlace`), and `ExcursionStateMachine` advances between `IDLE_OUT_OF_RANGE`, `STATIONARY_KNOWN_AP`, `FIELD_EXCURSION_ACTIVE`, and `FIELD_EXCURSION_SIGNAL_PAUSED`. `AlertEvaluator` tracks `CO₂`, `PM2.5`, and low-battery threshold alerts (and cancels active alerts when the monitor leaves range), and `RollingAverageTracker` maintains in-memory 8-hour and 24-hour rolling averages.
3. **Persistence (`storage`):** Each valid reading updates the fixed-size 14-day `.aqlring` circular buffer (`AqlRingBufferStore`) in `O(1)` in-place alongside excursion/slice/note metadata and pinned trip blobs (`MetadataDatabase`). Completed days roll up into local-only `daily_summary` stats and 9-bin histograms via `DailySummaryEngine`.
4. **Presentation & export (`ui`, `export`):** `MainActivity` observes immutable `LiveTelemetrySnapshot` updates over `LocalBinder`, renders custom Canvas charts (`DualPaneSlicerView`, `HistoryCalendarView`, `DailyHistogramView`), and exports or re-imports 4-sheet OOXML workbooks (`XlsxExporter`, `XlsxImporter`, `XlsxWorkbook`).

---

## 3. Package & Layer Architecture

All application code resides under `app/src/main/java/io/github/androidaql/` ([`hardware_tests/`](../hardware_tests/README.md) holds a separate Python test fixture and phone tests, outside the Gradle build):

| Package | Responsibility | Key Components |
| :--- | :--- | :--- |
| `ble` | Wire-protocol decoding & frame assembly | `QingpingBleParser`, `QingpingFrameAssembler` |
| `engine` | Pure telemetry, movement, and alert logic | `ExcursionStateMachine`, `GpsMovementFilter`, `StepMovementEstimator`, `AlertEvaluator`, `RollingAverageTracker` |
| `storage` | Fixed-size binary ring buffer, compressed pinned codec & SQLite metadata | `AqlRingBufferStore`, `PinnedSliceCodec`, `MetadataDatabase`, `DailySummaryEngine` |
| `export` | Self-contained 4-sheet OOXML `.xlsx` I/O | `XlsxWorkbook`, `XlsxExporter`, `XlsxImporter` |
| `util` | Shared diagnostics & unit formatting | `HardwareDiagnosticLogger`, `TemperatureUnitFormatter` |
| `service` | Background collection, GATT, notifications & harnesses | `AqlCollectorService`, `BleScanController`, `GattSessionController`, `GattSessionStateMachine`, `GattReconnectScheduler`, `QingpingGattProtocol`, `MovementCollector`, `WifiContextResolver`, `ServiceNotificationManager`, `CollectorPolicies`, `ServicePreferences` (`HotUiPrefsCache`), `CompanionDeviceHelper`, `AqlCompanionDeviceService`, `AqlAutoStartReceiver`, `AlertActionReceiver`, lazy `DemoReplayAndSeeder` / `DevCommandHandler` |
| `ui` | Single-activity host, tab controllers, views & dialogs | `MainActivity`, `LiveTabController`, `TripsTabController`, `HistoryTabController`, `HardwareBringUpTabController`, `DualPaneSlicerView`, `HistoryCalendarView`, `DailyHistogramView`, `TripSliceCardRenderer`, `TripFormatters`, modal dialogs, `UiKit`, `UiPreferences`, `XlsxShareCoordinator`, `PermissionsAndCompanionCoordinator`, `ScreenshotPresetRunner`, `TouchIndicatorOverlay` |

**Dependency direction:** `ui` and `service` depend downward on `ble`, `engine`, `storage`, `export`, and `util`. `ui` communicates with `service` through `AqlCollectorService.LocalBinder` and public service DTOs/listeners rather than reaching into internal subsystems.

---

## 4. Process, Threading & Lifecycle Boundaries

- **Single-process collector + binder:** `AqlCollectorService` runs in-process as `exported="false"`, exposing `LocalBinder` to `MainActivity` and scheduling work on `mainHandler` rather than spawning extra `HandlerThread`s or polling loops.
- **Lazy tab UI (`MainActivity`):** `MainActivity` hosts three user tabs (`Now`, `Trips`, `History` — driven by `LiveTabController`, `TripsTabController`, and `HistoryTabController`) plus an opt-in `HW Test` tab enabled when Developer Mode is active. Each tab view hierarchy is inflated lazily on first selection, and live listener updates target the active tab.
- **`DEV_COMMAND` entry point (`DevCommandActivity`):** `AndroidManifest.xml` exposes `<activity-alias>` `.ui.DevCommandActivity` (`targetActivity=".ui.MainActivity"`, `android:permission="android.permission.DUMP"`) as the `adb`-only entry point for `net.dyfis.androidaql.DEV_COMMAND`, while `MainActivity` and `ScreenshotPresetRunner` ignore direct `DEV_COMMAND` intents targeted at `MainActivity`.
- **Background wakeups & idle sleep:**
  - `AqlCompanionDeviceService` (`BIND_COMPANION_DEVICE_SERVICE`) observes paired monitor presence via `CompanionDeviceManager` so `AqlCollectorService` can sleep when the monitor is absent and wake when it returns.
  - `AqlAutoStartReceiver` handles `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED` when resume preconditions are met.
  - `AlertActionReceiver` handles notification action buttons (`Bookmark Trip`, stop actions, and dismissing prompts).
- **Foreground service type policy:** `AqlCollectorService` declares `foregroundServiceType="connectedDevice|location"` in `AndroidManifest.xml`. `startForegroundWithCurrentType()` requests `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or FOREGROUND_SERVICE_TYPE_LOCATION` upfront on start/bind whenever `CollectorPolicies.shouldRequestLocationForegroundServiceType(...)` permits (even while stationary or idle, so Android 14+ allows reading Wi-Fi SSID/BSSID and starting `LocationManager` later from the background), falling back to `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` alone when permission or background-start policy disallows location.
- **Permissions & hardware features:** Declares `BLUETOOTH_SCAN` (`usesPermissionFlags="neverForLocation"`) and `BLUETOOTH_CONNECT`, optional Location (`ACCESS_COARSE_LOCATION` / `ACCESS_FINE_LOCATION` / `ACCESS_BACKGROUND_LOCATION`) for Saved Wi-Fi SSID/BSSID detection and BLE-gated trip speed/accuracy, `ACTIVITY_RECOGNITION` for step-cadence speed fallback, `ACCESS_NETWORK_STATE` / `ACCESS_WIFI_STATE`, `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_CONNECTED_DEVICE` / `FOREGROUND_SERVICE_LOCATION`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED`, `REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE` / `REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND`, `<uses-feature android:name="android.hardware.bluetooth_le" android:required="true" />` (plus optional `companion_device_setup` and `wifi`), and `androidx.core.content.FileProvider` (`${applicationId}.fileprovider`) for `.xlsx` and diagnostic trace sharing.

---

## 5. Storage, Retention & Privacy Model

- **14-day `.aqlring` + SQLite split:** Continuous 15-second environmental slots (`CO₂`, `PM2.5`, `PM10`, temperature, humidity, battery, RSSI, scalar movement speed/accuracy, and `known_place_id`) write in `O(1)` to a pre-allocated `≈ 2.58 MB` circular binary file (`80,640` slots of 32 bytes + 96-byte header). Excursions, user slice annotations, notes, saved Wi-Fi places, frozen raw pinned-trip blobs, and environmental-only `daily_summary` histograms live in SQLite (`MetadataDatabase`).
- **Volatile coordinate handling:** Raw latitude/longitude fixes inside `GpsMovementFilter` and raw step counts inside `StepMovementEstimator` exist only in RAM while an active excursion is running, are converted into scalar speed/accuracy, and are wiped when sensing pauses or stops. Saved Wi-Fi identifiers never enter `daily_summary`.
- **Backup restore & newer-storage guard:** `AndroidManifest.xml` sets `android:allowBackup="true"` and `android:restoreAnyVersion="true"` (`v0.6.4+`) so rolling back from a newer release or beta still restores Auto Backups instead of silently starting empty and overwriting the cloud backup. Before opening SQLite or `.aqlring`, `MainActivity` and `AqlCollectorService` probe the on-disk SQLite `user_version` header and `.aqlring` format version/layout header (`MetadataDatabase.findUnsupportedNewerSchemaVersion`, `AqlRingBufferStore.findIncompatibleRingHeader`, plus an `onDowngrade` fallback for uncheckpointed WAL upgrades) so any incompatible newer schema or ring layout leaves on-disk files untouched, suppresses background auto-start, and directs the user to update AirSlice (or rejoin the beta) or clear app data. Because `restoreAnyVersion="true"` remains enabled, any future backwards-incompatible on-disk storage or preferences change must bump `MetadataDatabase.DB_VERSION` or `.aqlring` format version/layout.

---

## 6. Related Documentation

| Document | Scope |
| :--- | :--- |
| [`docs/requirements_spec.md`](requirements_spec.md) | Product requirements, state machine rules, filtering math, and UI workflows |
| [`docs/implementation/patterns.md`](implementation/patterns.md) | Runtime stack principles and app-wide modularization patterns |
| [`docs/implementation/ui.md`](implementation/ui.md) | `ui/` collaborator map and UI performance/correctness guardrails |
| [`docs/implementation/service.md`](implementation/service.md) | `service/` collaborator map and service/BLE battery guardrails |
| [`docs/implementation/battery_benchmarking.md`](implementation/battery_benchmarking.md) | Real-hardware battery and `.aqlring` slot-coverage benchmarking playbook |
| [`docs/binary_storage_format.md`](binary_storage_format.md) | Byte-level layout of `.aqlring` binary ring buffers and `AQL2` / legacy `AQLP` pinned blobs |
| [`docs/xlsx_export_schema.md`](xlsx_export_schema.md) | Contract for 4-sheet OOXML `.xlsx` trip exports and imports |
| [`docs/hardware_observations.md`](hardware_observations.md) | `CGDN1` radio, BLE advertisement, and GATT protocol observations |
| [`hardware_tests/README.md`](../hardware_tests/README.md) | `CGDN1` test fixture, test host setup, and phone tests |
| [`docs/RELEASE.md`](RELEASE.md) | Nix devShell, release signing, and Play Store publishing workflow |
