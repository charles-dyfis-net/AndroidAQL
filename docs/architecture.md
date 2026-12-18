# AndroidAQL Architecture & Refactoring Guide

## 1. Runtime & Battery Principles

- **Minimal runtime stack:** `app/build.gradle.kts` keeps runtime dependencies to `androidx.appcompat`, `androidx.core:core-ktx`, and `com.google.android.material` (`minSdk = 33`, `targetSdk = 37`, R8 enabled). Avoid DI containers, Compose, Fragments, Coroutines/Flow, reflection, or extra background threads/timers.
- **Single-owner lifecycle & scheduling:** Entrypoints own OS boundaries (`MainActivity` owns Activity lifecycle, `ActivityResultLauncher`s, and the single `AqlCollectorService` binding; `AqlCollectorService` owns `Service` lifecycle, foreground notification type, `LocalBinder`, `BroadcastReceiver`s, and `mainHandler`). Collaborators reuse those owners rather than adding threads or wakeups.
- **Hot-path allocation & wakeup discipline:** Gate work to active consumers/states, avoid per-packet or per-tick allocations and formatting, and coalesce or defer persistence/rendering updates whenever inputs have not changed.

---

## 2. App-Wide Refactoring & Modularization Patterns

Use these patterns when decomposing large components such as `MainActivity.kt` (completed) and `AqlCollectorService.kt` (completed):

- **Thin entrypoint shell + plain-Kotlin collaborators:** Extract cohesive subsystems into plain Kotlin classes with explicit constructor dependencies and narrow `Callbacks` interfaces. R8 devirtualizes/inlines these seams with zero framework overhead.
- **Isolate dev, demo, and test-automation harnesses:** Separate dev intents, demo seeders, and screenshot runners (e.g., `ScreenshotPresetRunner`) behind lazy collaborators so production paths stay clean and unused dev state costs zero memory/CPU.
- **Centralize `SharedPreferences` in typed helpers:** Avoid scattered raw preference strings and ad-hoc parsing. Group preference keys, defaults, and typed getters/setters in dedicated stores (e.g., `UiPreferences.kt` for `aql_ui_prefs`, `ServicePreferences.kt` for service preference stores).
- **Extract pure logic for JVM unit tests:** Move pure calculations, state transitions, debouncing decisions, and string/metric formatting into top-level or companion helpers (e.g., `TripFormatters.kt`, `computeSliceCardsRenderKey()`) so `testDebugUnitTest` can verify them directly without Android mocks.
- **Preserve external & test contracts via thin forwarders:** Keep public/internal contracts intact across phases (`Intent` actions/extras, `LocalBinder` APIs, `SharedPreferences` keys, and `internal ...ForTesting` hooks) using 1-line delegating forwarders where needed so existing JVM tests, instrumentation tests, and helper scripts stay green.
- **Phased extraction & commit boundaries:** Extract pure helpers, preference stores, and dev/demo harnesses first, then extract stateful coordinators one boundary at a time—running `./gradlew testDebugUnitTest lintDebug` and managed-device instrumentation tests and committing at each phase boundary.
- **Kotlin compiler hygiene:**
  - Explicitly annotate `by lazy` collaborator property types when lambdas/callbacks reference the property reciprocally (`private val foo: Foo by lazy { ... }`) to avoid recursive type-inference errors.
  - Use `@param:` on constructor-property annotations (e.g., `@param:ColorInt`) to prevent `KT-73255` compiler warnings.

---

## 3. UI Architecture (`io.github.androidaql.ui`)

### Module Map
- `MainActivity.kt` → Activity shell, lifecycle, `ActivityResultLauncher` registrations, single `AqlCollectorService` binding, active-tab routing, top/bottom chrome, exit confirmation, settings wiring.
- Tab controllers (`TabController` in `UiKit.kt`) → `LiveTabController.kt`, `TripsTabController.kt`, `HistoryTabController.kt`, `HardwareBringUpTabController.kt`.
- Modal dialogs → `TripDialogs.kt`, `TimelineNoteDialogs.kt`, `SettingsActionDialogs.kt`, `SettingsScreenDialog.kt`.
- Coordinators & dev harness → `PermissionsAndCompanionCoordinator.kt`, `XlsxShareCoordinator.kt`, `ScreenshotPresetRunner.kt`.
- Shared primitives, renderers & prefs → `UiKit.kt` (`UiColors` `@ColorInt`, `Context.dp()`, `roundedRect()`, `UiTimeFormatters`, `DialogRegistry`, `installTouchOverlayIfEnabled()`), `TripFormatters.kt`, `TripSliceCardRenderer.kt`, `UiPreferences.kt`.

### UI Performance & Correctness Guardrails
- **Lazy tab creation & active-tab dispatch gating:** Inflate each tab lazily in the host `FrameLayout` on first selection, and gate `serviceListener`, `onServiceConnected()`, and `onResume()` refreshes to `activeTabIndex` so hidden tabs (especially Developer HW Test and History DB/ring-buffer queries) do zero background work.
- **No per-tick or per-scrub allocations:** Reuse cached drawables and prebuilt formatters; never parse hex colors or allocate `DateTimeFormatter` / `GradientDrawable` instances inside telemetry ticks, scroll listeners, or chart scrub callbacks.
- **Never share mutable `GradientDrawable` instances across sibling views:** Give each card/chip its own `GradientDrawable` and mutate its border in place (e.g., via `setStroke()`) when selection/highlight changes.
- **Key-gate portrait slice-card rebuilds:** Compare `computeSliceCardsRenderKey()` before tearing down and rebuilding `slicesContainer` on live telemetry ticks.
- **Dialogs & instrumentation stability:** Register transient dialogs in `DialogRegistry`, apply `installTouchOverlayIfEnabled(dialog.window)` for screenshot/walkthrough dialogs, and preserve exact `Button` labels checked by `MainActivitySmokeTest`.

---

## 4. Service Architecture (`io.github.androidaql.service`)

### Module Map
- `AqlCollectorService.kt` → `Service` lifecycle, foreground service type selection (`CONNECTED_DEVICE` / `LOCATION`), `LocalBinder`, power/screen `BroadcastReceiver`s, `mainHandler` watchdog and companion-presence sleep loop, telemetry ingestion pipeline, public DTOs/enums, and thin delegating contract forwarders.
- `ServicePreferences.kt` → Typed `SharedPreferences` stores for `aql_dev_keepalive`, `aql_qingping_bond` (with cached 16-byte auth token), and service keys in `aql_ui_prefs`, plus `HotUiPrefsCache` (strong-referenced `OnSharedPreferenceChangeListener`).
- `CollectorPolicies.kt` → Cross-cutting pure lifecycle, watchdog interval, excursion persistence, foreground service type, and companion-sleep policies.
- `BleScanController.kt` → BLE scan lifecycle, scan filter/mode/offloaded-batch scheduler, pre-allocated `ParcelUuid` service-data extraction, single-pass batch handling, FE95 frame-counter reset detection, and co-located pure scan policies.
- `QingpingGattProtocol.kt` → Pure-Kotlin (zero Android imports) GATT frame encoder, script sanitizer, Wi-Fi notify parser, keep-alive window policies, and session planners (`PlannedGattOp`).
- `GattSessionController.kt` → Stateful `BluetoothGatt` connection, retry/watchdog, and single-delay `Wait`-paced op runner executing `QingpingGattProtocol` plans.
- `MovementCollector.kt` → GPS (`LocationManager`) and hardware step-detector (`SensorManager`) lifecycle with co-located pure cadence/backoff policies.
- `WifiContextResolver.kt` → `ConnectivityManager` Wi-Fi callback, SSID/BSSID resolution, known-place matching, background-restriction tracking, and co-located pure Wi-Fi policies.
- `ServiceNotificationManager.kt` → Foreground status, air-quality alert, manual-trip-stop, restricted-Wi-Fi, resume-required, and companion-link notification builders/posters with cached `NotificationManager` and co-located pure notification policies.
- Lazy dev/demo harnesses → `DemoReplayAndSeeder.kt` (demo telemetry stream, XLSX replay, demo database/calendar seeders) and `DevCommandHandler.kt` (`ACTION_DEV_COMMAND` intent router and path-confined file resolution).
- Companion & system entrypoints → `CompanionDeviceHelper.kt`, `AqlCompanionDeviceService.kt`, `AqlAutoStartReceiver.kt`, `AlertActionReceiver.kt`.

### Service Performance & Correctness Guardrails
- **Screen-off structural notification fast path:** Before formatting status notification body strings, check `ServiceNotificationManager.hasStructuralStatusNotificationChange(...)` when `!isScreenInteractive` and skip both formatting and `NotificationManager.notify()` on metric-only ticks.
- **Zero-`HashMap` BLE extraction & single-pass batching:** Read service-data payloads with `ScanRecord.getServiceData(...)` using pre-allocated `ParcelUuid` instances instead of iterating `record.serviceData` maps, and evaluate scan-mode/filter policy once per `onBatchScanResults()` batch.
- **Hot-path preference, formatter & log gating:** Read `developerModeEnabled` and `autoOfflineProvisioning` from `HotUiPrefsCache` (held via a strong listener field unregistered in `onDestroy()`), reuse cached `DateTimeFormatter` and `NotificationManager` instances, and skip raw-frame log formatting when `!developerModeEnabled && !hasBoundUiClients`.
- **Single-delay GATT waits:** Schedule GATT pauses with a single `PlannedGattOp.Wait(durationMs)` `Handler.postDelayed` timer instead of chained 320 ms empty-lambda ticks.
- **Side-effect-free snapshot & sensor reads:** Read `ExcursionStateMachine.currentEffectiveBleMode()` and `stateMachine.currentState` in `buildSnapshot()` and `refreshStepSensorRegistration()` rather than calling `onTimerTick()` without `applyStateTransition()`, so excursion close transitions are never silently swallowed.
- **Lazy dev/demo isolation:** Keep `DemoReplayAndSeeder` and `DevCommandHandler` lazily allocated on first dev/demo action; production paths (including `importExcursionFromXlsx(..., timeShiftToNow = false)`) must never instantiate them.
