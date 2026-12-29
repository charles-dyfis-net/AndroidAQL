# AndroidAQL (`AirSlice`)

**`AirSlice: CO2 & PM2.5 Air Log`** (`net.dyfis.androidaql` / `io.github.androidaql`) is an offline-first Android 13+ (`minSdk = 33`, `targetSdk = 37`) BLE companion logger for **Qingping Air Monitor Lite (`CGDN1`)** and **BTHome v2 (`0xFCD2`)** monitors.

## Documentation Map

| Area / Task | Document |
| :--- | :--- |
| High-level package map, runtime data flow & manifest/permission boundaries | `docs/architecture.md` |
| Runtime stack principles & modularization patterns | `docs/implementation/patterns.md` |
| `ui/` module map & UI performance guardrails | `docs/implementation/ui.md` |
| `service/` module map & service/BLE guardrails | `docs/implementation/service.md` |
| Real-hardware battery & `.aqlring` coverage benchmarking | `docs/implementation/battery_benchmarking.md` |
| Product requirements, state machine, data model, alerts & UI workflows | `docs/requirements_spec.md` |
| `.aqlring` binary ring buffer & `AQL2` / legacy `AQLP` pinned trip payload layout | `docs/binary_storage_format.md` |
| 4-sheet OOXML `.xlsx` export/import schema | `docs/xlsx_export_schema.md` |
| `CGDN1` hardware, timer & GATT wire-protocol observations | `docs/hardware_observations.md` |
| Hardware tests: `CGDN1` test fixture, test host & phone tests | `hardware_tests/README.md`, `hardware_tests/device_tests/README.md`, `hardware_tests/integration_test_spec.md` |
| Release, Nix devShell, signing & Play Store workflow | `docs/RELEASE.md` |
| End-user documentation | `README.md`, `docs/FAQ.md`, `docs/trip_slicing_guide.md`, `docs/how_cgdn1_works.md`, `docs/PRIVACY_POLICY.md` |

## Workspace Rules

Enforceable repository invariants live in `.agents/rules/`:
- `.agents/rules/architecture.md` — runtime stack constraints, thin entrypoints & contract preservation
- `.agents/rules/android-verification.md` — unit, lint & Gradle Managed Device test requirements
- `.agents/rules/documentation.md` — anti-drift doc sync & verification guardrails
