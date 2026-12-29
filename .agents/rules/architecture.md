---
trigger: always_on
---

# AndroidAQL Architecture Invariants

- **Preserve the lean 3-dependency runtime:** Do not introduce Jetpack Compose, Fragments/`FragmentManager`, Hilt/Dagger, ViewModel/LiveData, Navigation Component, Coroutines/Flow, extra `HandlerThread`s, extra `ServiceConnection` bindings, or polling timers.
- **Keep Android entrypoints as thin shells:** Limit `MainActivity.kt`, `AqlCollectorService.kt`, and `BroadcastReceiver`s to lifecycle, IPC (`LocalBinder`), foreground/system registrations, and routing. Delegate domain subsystems to plain-Kotlin collaborators with explicit dependencies and typed `SharedPreferences` helpers.
- **Isolate dev/demo harnesses & preserve contracts:** Keep dev/demo/automation triggers lazily isolated from production flows, and preserve existing `Intent` actions/extras, `LocalBinder` APIs, `SharedPreferences` keys, and `internal ...ForTesting` hooks across refactors.
- **Read the architecture and implementation guides before UI or service edits:** Read `docs/architecture.md` for the overall package/runtime structure and `docs/implementation/patterns.md` for app-wide conventions. Read `docs/implementation/ui.md` before modifying `app/src/main/java/io/github/androidaql/ui/`, and `docs/implementation/service.md` before modifying `app/src/main/java/io/github/androidaql/service/`.
- **Update the hardware tests with the contracts they rely on:** `hardware_tests/device_tests/` depends on the details below. Change them only together with the tests, in the same commit:
  - `DEV_COMMAND` extras and its `DevCommandActivity` entry point.
  - The path `files/hw_bringup_trace.jsonl` and the names and fields of `BLE_ADV_FDCD*`, `BLE_SCAN_STARTED`, `GATT_CONNECTION_STATE`, `GATT_CHAR_WRITE`, `GATT_AUTH_REJECTED`, `GATT_AUTH_TIMEOUT`, `GATT_SESSION_SUMMARY`, `DEV_WIFI_CONFIG_QUEUED`, `DEV_WIFI_CONFIG_STATUS`, `DEV_OTA_STATUS`, and `DEV_OTA_REFUSED`.
  - `shared_prefs/aql_qingping_bond.xml`: its path, per-monitor key format, and one entry per line.
  - The parts of `app/build.gradle.kts` and `QingpingBleParser.kt` that `build_app.py` edits as text. It stops with an error if it cannot find most of them.
