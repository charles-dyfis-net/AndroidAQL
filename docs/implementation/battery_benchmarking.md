# Real-Hardware Battery & Coverage Benchmarking

Playbook for measuring background power utilization and `.aqlring` slot completeness accurately on physical Android hardware without disturbing production installs or real `CGDN1` monitors.

See [`service.md`](service.md) for the service/BLE guardrails that these benchmarks verify and [`patterns.md`](patterns.md) for broader runtime principles.

---

## 1. Build Variant & Beacon Isolation

- **Always benchmark `assembleBenchmark`, never `app-debug.apk`:**
  ```bash
  ./gradlew assembleBenchmark
  ```
  The `benchmark` build type is non-debuggable, R8-enabled (matching release ART/shrinking behavior), debug-signed (so it swaps cleanly in place with `debug` builds without wiping app data or permissions), and configured with `BleIdentifierMode.TEST_ONLY`:
  - Recognizes only test identifiers (`0xA050`, `0xA051`, `0xA095`, `"AirSlice TestMonitor"`).
  - Ignores real `CGDN1` / BTHome v2 beacons (`0xFDCD`, `0xFCD2`, `0xFE95`), preventing interference with nearby production monitors.
  - The fixture in [`hardware_tests/`](../../hardware_tests/README.md) broadcasts these test identifiers.
- Confirm the installed APK is non-debuggable via `adb shell dumpsys package net.dyfis.androidaql` (`flags=` must not contain `DEBUGGABLE`).

---

## 2. Device, Radio & Window Hygiene

- **Airplane Mode ON + Wi-Fi ON + Bluetooth ON:** On a dedicated test phone without active cellular service, out-of-service cellular searching burns ≈ 22–28 mAh/h — enough to dominate total discharge and obscure BLE savings. Turning Airplane Mode on and re-enabling Wi-Fi and Bluetooth removes that confound completely.
- **Use USB ADB before and after runs only:** Wireless ADB (`adb tcpip`) drops inbound TCP connections during Deep Doze and should not be used to poll mid-run. Unplug USB for the entire measurement window so charging/wake locks never contaminate stats.
- **Run 4–8 h windows from a reproducible charge level:**
  - Short (1–1.5 h) runs are fine for wakeup counts and AP uptime, but Pixel fuel-gauge quantization and one-off Wi-Fi bursts make `Charge counter` mA and `Discharge − wifi` noisy.
  - Over 4–8 h (ideally starting from a full/100% charge), `Charge counter` mA and `batterystats` `Discharge` mAh/h converge within ≈ 4–5%.
  - Note: Android Battery Defender may hold voltage/capacity near its capped limit while reporting `100%` (`status: 2`, `Capacity level: 5`); treat that steady state as the reproducible starting point.
- **True zero-app control:** Use `adb shell pm disable-user --user 0 net.dyfis.androidaql` (and `pm enable` afterward), **not** `am force-stop`. Whenever a companion monitor is linked, `AqlCompanionDeviceService` auto-resurrects the app ≈ 2 s after `force-stop`.

---

## 3. Capturing & Evaluating Metrics

1. Reset stats right before unplugging:
   ```bash
   adb shell dumpsys batterystats --reset
   ```
2. Save `t0` (before unplugging) and `t1` (immediately after re-plugging) snapshots under a gitignored directory such as `./tmp/battery_bench/<run_id>/`:
   - `dumpsys battery`
   - `dumpsys batterystats` (`t1` only needed after reset)
   - `dumpsys bluetooth_manager`
   - `dumpsys powerstats`
   - Metadata (`date +%s`, `pidof net.dyfis.androidaql`, `airplane_mode_on`, `wifi_on`, `bluetooth_on`, `versionName`, `mWakefulness`).
3. **Never judge BLE cost from Settings app-level `%` or `UID` alone.** System-level AP uptime and Bluetooth wake aborts often dominate unbatched scan cost even when per-app CPU/BT attribution looks tiny. Compare all of:
   - `AP Uptime %` (`Time on battery` uptime ratio)
   - `Discharge` (mAh/h), `Charge counter` delta (mA), and `Discharge − wifi` (mAh/h)
   - Global `wakelock`, `bluetooth`, and `cpu` apps totals (mAh/h), plus `ambient_display` (mAh/h) as a sanity check across runs
   - Per-UID breakdown: `u0a308` (especially `NotificationManagerService:post:net.dyfis.androidaql` count and wakelock duration), `1002` (Bluetooth), and `1000` (system)
   - Wakeup counts per hour: `bt_host_wake`, `odm:btbcm` suspend aborts, and `rtc-alarm0`
   - Bluetooth stack `Scans per mode`, `Ongoing`/`Last` scan `DELAY_MS` and `Results`, and `Current Consumption Severities` (`NORMAL` / `MEDIUM` / `HIGH`).

---

## 4. Pair Power Metrics with `.aqlring` Slot Coverage

Power savings are invalid if Deep Doze alarm deferrals silently drop telemetry. Always verify 15-second slot fill percentage and `maxGap` over `[t0 + 15s, t1 − 15s]` alongside `hw_bringup_trace.jsonl` (`BLE_SCAN_MODE_CHANGED`, `BLE_BATCH_STALE_FLUSH`, `COMPANION_DEVICE_APPEARED` `wake_boost_applied`).

Because `benchmark` and `debug` share `versionCode=2` and debug signing, private app files can be pulled without clearing app data or companion associations via a brief in-place swap:

1. `adb install -r app/build/outputs/apk/debug/app-debug.apk`
2. `adb exec-out run-as net.dyfis.androidaql cat files/device_1.aqlring > ./tmp/battery_bench/device_1.aqlring`
3. `adb exec-out run-as net.dyfis.androidaql cat files/hw_bringup_trace.jsonl > ./tmp/battery_bench/hw_bringup_trace.jsonl`
4. `adb install -r app/build/outputs/apk/benchmark/app-benchmark.apk`

---

## 5. Benchmarking Historical Git Tags

When comparing against an older release tag that predates `BleIdentifierMode.TEST_ONLY` or the `benchmark` build type:

- Create an ephemeral detached worktree under `./tmp/` (e.g., `git worktree add --detach ./tmp/worktree-<tag> <tag>`). Do not modify the main working tree.
- Apply only the minimal patch needed to talk to the test beacon and install safely:
  1. Add a `benchmark` build type in `app/build.gradle.kts` (`initWith(release)`, debug signing, `isDebuggable = false`, R8 enabled).
  2. Swap `0xFDCD` / `0xFCD2` / `0xFE95` UUIDs, AD-header prefixes, and monitor name filters to `0xA050` / `0xA051` / `0xA095` / `"AirSlice TestMonitor"` (and `"AirSlice Test.*"` in `CompanionDeviceHelper.kt`).
  3. If the historical tag uses an older `MetadataDatabase.DB_VERSION` whose newer version only added tables with `CREATE TABLE IF NOT EXISTS`, add a temporary no-op `onDowngrade(...)` override so in-place `adb install -r` preserves permissions and companion links.
- Do **not** alter the historical tag's scan mode, caching, notification, or watchdog behavior.
- Build with `ANDROID_HOME=<sdk_path> ./gradlew assembleBenchmark` (since `local.properties` is gitignored and absent in fresh worktrees).
