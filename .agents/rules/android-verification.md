---
trigger: always_on
---

# Verification & Testing Guardrails

- **Run unit and managed-device instrumentation tests before completing code changes:** Before declaring a code change complete (skip only for pure docs/comment edits), run both JVM unit tests and the Gradle Managed Device instrumentation suites covering both the minimum supported API level and the current managed API image defined in `app/build.gradle.kts` (`testOptions.managedDevices.localDevices`):
  - `./gradlew testDebugUnitTest lintDebug`
  - `./gradlew pixel6Api33DebugAndroidTest pixel6Api35DebugAndroidTest` (or all configured local managed devices if updated in `app/build.gradle.kts`)
- **Prefer Gradle Managed Devices over manual AVD management:** Check `app/build.gradle.kts` `testOptions.managedDevices` first rather than manually booting standalone AVDs, and do not disturb or kill any user-attached physical devices or running emulators.
- **Run the phone tests for BLE and GATT changes when the equipment is available:** Changes to scanning, GATT sessions, or developer commands should also pass `hardware_tests/device_tests/` (`wifi_sim.py` and `app_sim.py`, about 16 minutes). They need a phone and a test host, so without them, report that these tests were not run rather than treating the work as blocked.
