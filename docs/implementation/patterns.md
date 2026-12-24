# Runtime Principles & Modularization Patterns

App-wide runtime constraints, battery discipline, and modularization conventions for AndroidAQL (`net.dyfis.androidaql` / `io.github.androidaql`).

For the high-level package and runtime overview, see [`docs/architecture.md`](../architecture.md); for product behavior and domain requirements, see [`docs/requirements_spec.md`](../requirements_spec.md). Area-specific guides live alongside this document:

- [`ui.md`](ui.md) — `io.github.androidaql.ui` module map and UI performance guardrails
- [`service.md`](service.md) — `io.github.androidaql.service` module map and service/BLE guardrails
- [`battery_benchmarking.md`](battery_benchmarking.md) — Real-hardware power and `.aqlring` slot-coverage benchmarking playbook

---

## 1. Runtime & Battery Principles

- **Minimal runtime stack:** `app/build.gradle.kts` keeps runtime dependencies to `androidx.appcompat`, `androidx.core:core-ktx`, and `com.google.android.material` (`minSdk = 33`, `targetSdk = 37`, R8 enabled). Avoid DI containers, Compose, Fragments, Coroutines/Flow, reflection, or extra background threads/timers.
- **Single-owner lifecycle & scheduling:** Entrypoints own OS boundaries (`MainActivity` owns Activity lifecycle, `ActivityResultLauncher`s, and the single `AqlCollectorService` binding; `AqlCollectorService` owns `Service` lifecycle, foreground notification type, `LocalBinder`, `BroadcastReceiver`s, and `mainHandler`). Collaborators reuse those owners rather than adding threads or wakeups.
- **Hot-path allocation & wakeup discipline:** Gate work to active consumers/states, avoid per-packet or per-tick allocations and formatting, and coalesce or defer persistence/rendering updates whenever inputs have not changed.

---

## 2. App-Wide Refactoring & Modularization Patterns

Use these patterns when decomposing or extending large components such as `MainActivity.kt` and `AqlCollectorService.kt`:

- **Thin entrypoint shell + plain-Kotlin collaborators:** Extract cohesive subsystems into plain Kotlin classes with explicit constructor dependencies and narrow `Callbacks` interfaces. R8 devirtualizes/inlines these seams with zero framework overhead.
- **Isolate dev, demo, and test-automation harnesses:** Separate dev intents, demo seeders, and screenshot runners (e.g., `ScreenshotPresetRunner`) behind lazy collaborators so production paths stay clean and unused dev state costs zero memory/CPU.
- **Centralize `SharedPreferences` in typed helpers:** Avoid scattered raw preference strings and ad-hoc parsing. Group preference keys, defaults, and typed getters/setters in dedicated stores (e.g., `UiPreferences.kt` for `aql_ui_prefs`, `ServicePreferences.kt` for service preference stores; existing legacy callers are limited to `CompanionDeviceHelper.kt` for link-suggestion flags in `aql_ui_prefs` and `TemperatureUnitFormatter.kt` for `aql_user_prefs`).
- **Extract pure logic for JVM unit tests:** Move pure calculations, state transitions, debouncing decisions, and string/metric formatting into top-level or companion helpers (e.g., `TripFormatters.kt`, `computeSliceCardsRenderKey()`, `QingpingGattProtocol`) so `testDebugUnitTest` can verify them directly without Android mocks.
- **Preserve external & test contracts via thin forwarders:** Keep public/internal contracts intact across edits (`Intent` actions/extras, `LocalBinder` APIs, `SharedPreferences` keys, and `internal ...ForTesting` hooks) using 1-line delegating forwarders where needed so existing JVM tests, instrumentation tests, and helper scripts stay green.
- **Phased extraction & commit boundaries:** Extract pure helpers, preference stores, and dev/demo harnesses first, then extract stateful coordinators one boundary at a time—running `./gradlew testDebugUnitTest lintDebug` and managed-device instrumentation tests and committing at each phase boundary.
- **Kotlin compiler hygiene:**
  - Explicitly annotate `by lazy` collaborator property types when lambdas/callbacks reference the property reciprocally (`private val foo: Foo by lazy { ... }`) to avoid recursive type-inference errors.
  - Use `@param:` on constructor-property annotations (e.g., `@param:ColorInt`) to prevent `KT-73255` compiler warnings.
