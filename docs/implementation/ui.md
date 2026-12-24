# UI Architecture & Guardrails (`io.github.androidaql.ui`)

Collaborator module map and performance/correctness guardrails for code under `app/src/main/java/io/github/androidaql/ui/`.

See [`patterns.md`](patterns.md) for app-wide runtime/modularization conventions, [`service.md`](service.md) for service/BLE collaborators, and [`docs/architecture.md`](../architecture.md) for overall package boundaries.

---

## Module Map

- `MainActivity.kt` → Activity shell, lifecycle, `ActivityResultLauncher` registrations, single `AqlCollectorService` binding, active-tab routing, top/bottom chrome, exit confirmation, settings wiring.
- Tab controllers (`TabController` in `UiKit.kt`) → `LiveTabController.kt`, `TripsTabController.kt`, `HistoryTabController.kt`, `HardwareBringUpTabController.kt`.
- Custom Canvas views & overlays → `DualPaneSlicerView.kt`, `HistoryCalendarView.kt`, `DailyHistogramView.kt`, `TouchIndicatorOverlay.kt`.
- Modal dialogs → `TripDialogs.kt`, `TimelineNoteDialogs.kt`, `SettingsActionDialogs.kt`, `SettingsScreenDialog.kt`.
- Coordinators & dev harness → `PermissionsAndCompanionCoordinator.kt`, `XlsxShareCoordinator.kt`, `ScreenshotPresetRunner.kt`.
- Shared primitives, renderers & prefs → `UiKit.kt` (`UiColors` `@ColorInt`, `Context.dp()`, `roundedRect()`, `UiTimeFormatters`, `DialogRegistry`, `installTouchOverlayIfEnabled()`), `TripFormatters.kt`, `TripSliceCardRenderer.kt`, `UiPreferences.kt`.

---

## UI Performance & Correctness Guardrails

- **Lazy tab creation & active-tab dispatch gating:** Inflate each tab lazily in the host `FrameLayout` on first selection, and gate `serviceListener`, `onServiceConnected()`, and `onResume()` refreshes to `activeTabIndex` so hidden tabs (especially Developer HW Test and History DB/ring-buffer queries) do zero background work.
- **No per-tick or per-scrub allocations:** Reuse cached drawables and `UiTimeFormatters`; never allocate `DateTimeFormatter` / `GradientDrawable` instances inside telemetry ticks, scroll listeners, or chart scrub callbacks, and avoid introducing `Color.parseColor(...)` calls on hot redraw paths (existing custom Canvas views still contain legacy `Color.parseColor(...)` calls in `onDraw()`).
- **Never share mutable `GradientDrawable` instances across sibling views:** Give each card/chip its own `GradientDrawable` and mutate its border in place (e.g., via `setStroke()`) when selection/highlight changes.
- **Key-gate portrait slice-card rebuilds:** Compare `computeSliceCardsRenderKey()` before tearing down and rebuilding `slicesContainer` on live telemetry ticks.
- **Dialogs & instrumentation stability:** Register transient `AlertDialog`s in `DialogRegistry` (`SettingsScreenDialog` is tracked via `MainActivity.activeSettingsDialog`), apply `installTouchOverlayIfEnabled(dialog.window)` for screenshot/walkthrough dialogs, and preserve exact `Button` labels checked by `MainActivitySmokeTest`.
