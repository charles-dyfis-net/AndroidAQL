---
trigger: always_on
---

# Documentation Accuracy & Anti-Drift Guardrails

- **Update owning docs in the same change:** Before finishing a code change that alters any area below, update its owning document (or explicitly flag any intentionally deferred doc update):
  - Packages, `AndroidManifest.xml` components/permissions/FGS types, SDK versions, or dependencies (`app/build.gradle.kts`) → `docs/architecture.md`
  - Files added/removed/renamed under `ui/` or `service/`, `SharedPreferences` stores, or hot-path caching/performance behavior → `docs/implementation_guidelines.md`
  - State machine rules, timeouts, alerts, notifications, retention, Settings options, SQLite schema (`MetadataDatabase.kt`), or UI workflows → `docs/requirements_spec.md` (and `README.md`, `docs/FAQ.md`, `docs/trip_slicing_guide.md`, or `docs/how_cgdn1_works.md` when end-user behavior changes)
  - `.aqlring` / `AQLP` binary format (`AqlRingBufferStore.kt`) → `docs/binary_storage_format.md`
  - `.xlsx` sheets/columns (`XlsxExporter.kt` / `XlsxImporter.kt`) → `docs/xlsx_export_schema.md`
  - `CGDN1` BLE/GATT protocol behavior (`QingpingBleParser.kt` / `QingpingGattProtocol.kt`) → `docs/hardware_observations.md`
- **Preserve doc boundaries:** Keep product behavior in `docs/requirements_spec.md`, codebase/runtime structure in `docs/architecture.md`, and `ui/`/`service/` coding and performance guardrails in `docs/implementation_guidelines.md`. Cross-link instead of duplicating schemas, diagrams, or low-level details.
- **Verify doc claims against source:** When writing or auditing documentation, check file paths, Kotlin symbols, `AndroidManifest.xml` flags, `app/build.gradle.kts` SDK/dependencies, `MetadataDatabase.kt` columns, and `app/src/main/res/values/strings.xml` labels directly against the code. Mark unimplemented backlog items explicitly as unimplemented.
