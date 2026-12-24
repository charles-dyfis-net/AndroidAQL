---
trigger: always_on
---

# AndroidAQL Architecture Invariants

- **Preserve the lean 3-dependency runtime:** Do not introduce Jetpack Compose, Fragments/`FragmentManager`, Hilt/Dagger, ViewModel/LiveData, Navigation Component, Coroutines/Flow, extra `HandlerThread`s, extra `ServiceConnection` bindings, or polling timers.
- **Keep Android entrypoints as thin shells:** Limit `MainActivity.kt`, `AqlCollectorService.kt`, and `BroadcastReceiver`s to lifecycle, IPC (`LocalBinder`), foreground/system registrations, and routing. Delegate domain subsystems to plain-Kotlin collaborators with explicit dependencies and typed `SharedPreferences` helpers.
- **Isolate dev/demo harnesses & preserve contracts:** Keep dev/demo/automation triggers lazily isolated from production flows, and preserve existing `Intent` actions/extras, `LocalBinder` APIs, `SharedPreferences` keys, and `internal ...ForTesting` hooks across refactors.
- **Read the architecture and implementation guides before UI or service edits:** Read `docs/architecture.md` for the overall package/runtime structure and `docs/implementation/patterns.md` for app-wide conventions. Read `docs/implementation/ui.md` before modifying `app/src/main/java/io/github/androidaql/ui/`, and `docs/implementation/service.md` before modifying `app/src/main/java/io/github/androidaql/service/`.
