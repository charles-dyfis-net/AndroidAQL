# Requirements: Raspberry Pi 400 CGDN1 test fixture for AirSlice

**Status:** the original requirements from before the fixture was built, kept for their reasoning. Parts are superseded: `README.md` describes the fixture as it is, and
`integration_test_spec.md` the tests. Files under `captures/` are private recordings and are not in git.

## 1. Goals, in priority order

1. **Battery benchmarking** (Phase 1): measure what individual AirSlice optimizations save, on real radio.
2. **Stock CGDN1 behaviour without the hardware** (Phase 2): offline setup, Wi-Fi setup, keep-alive, timers.
3. **Upgrade by URL to ESPHome** (Phase 2): the whole path from app command to BTHome readings.

Hardware: the supplied image is for a Raspberry Pi 400. Tests run on a phone with test builds. Phones running the production app must never react to the fixture.

## 2. Isolation from production installs

Anything sent over the air uses test aliases. Real identifiers are used only on a virtual radio (§7).

| Real identifier | Over-the-air alias | App support today |
| :--- | :--- | :--- |
| Service data `0xFDCD` | `0xA050` | debug builds |
| Service data `0xFCD2` | `0xA051` | debug builds |
| Service data `0xFE95` | `0xA095` | **none** |
| Name `Qingping Air Monitor Lite` | `AirSlice TestMonitor` | **none** |

- Never advertise a real identifier over the air. There is no override flag.
- No advertised or GATT device name may contain `Qingping`, `ClearGrass`, `Air Monitor` or `CGDN1` (the app matches all four).
- GATT service and characteristic UUIDs stay exactly as stock: the app sees them only after connecting.

## 3. Changes needed in AndroidAQL

### Phase 1, as small separate commits
- **Identifier mode, fixed at build time** (needs `buildFeatures.buildConfig = true`):

  | Build type | Accepts |
  | :--- | :--- |
  | `release` | real identifiers only |
  | `benchmark` | aliases only, replacing the real identifiers one for one |
  | `debug` | both |

  One-for-one replacement keeps `benchmark`'s scan filter count and per-packet lookups the same as `release`, and makes it ignore real monitors nearby. All four aliases go in now, including the two only Phase 2 transmits.
- **`benchmark` build type:** not debuggable, same R8 optimization as `release`, signed with the debug key.
- Only BLE identifier selection moves to the new mode. Developer commands, XLSX playback and screenshot automation keep their current `FLAG_DEBUGGABLE` / Developer Mode gates.
- Make the isolation tests cover the code that runs, in all three modes, without adding a per-packet `HashMap`. Retire `selectTelemetryServiceData`, which the app never calls.
- Correct `docs/hardware_observations.md` §3: over the air, both `0xFDCD` and `0xFE95` come from one public address (`:BC`); `:BA` appears only inside payloads. §3.1 also calls telemetry non-connectable, but the 12 November capture shows it as connectable `ADV_IND` in `0x0A` mode.

### Separate fix, not a benchmarking blocker
- Any device advertising `0xFE95` is treated as a Qingping, so the app may connect to unrelated Xiaomi devices and read their characteristics. Check the MiBeacon product ID (`0x0C3D` on the unit observed; other hardware revisions are unchecked). The fixture's `0xA095` data must carry that ID.

## 4. Software shape

- One Python device model using [Bumble](https://google.github.io/bumble/platforms/linux.html) (`python3Packages.bumble`; check the version in the flake's `nixpkgs` pin), with the radio transport swappable.
- On the Pi, Bumble takes the controller through an exclusive HCI socket. `bluetoothd` is off, but firmware upload and UART attach (`BCM4345C5.hcd` on the Pi 400) must still happen, and `hci0` must be down before Bumble opens it.
- Use the Pi's factory public address, as stock uses a public one. The address inside stock-persona payloads is that address minus 2.
- NixOS flake producing an `aarch64` SD image: SSH by key, Ethernet preferred (keeps Wi-Fi out of the shared radio), mDNS, `btmon`.
- Control by CLI (`airslice-beacon status|start|stop|scenario|replay`) and a `systemd` unit.

## 5. Phase 1: broadcasting and battery measurement

### 5.1 Personas

Legacy advertising, at most 31 bytes, little-endian.

**Stock configured (default, `0xA050`).** Most users run stock firmware. Connectable (`ADV_IND`); no GATT service is needed in Phase 1. The scan response carries the test name.
```
02 01 06 1B 16 50 A0 88 24 01 00 00 51 A0 02 01 04 E1 00 B0 01 12 04 0C 00 13 00 13 02 79 04
```
`88` frame control, `24` product ID, reversed synthetic MAC, then temperature/humidity (0.1 units), PM2.5/PM10, CO2. No battery field.
Cadence, selectable: `idle` (default) is one packet every 1022.5 ms, as measured on 26 December 2026 from a stock 4.8.5 unit in `0x88` mode on USB power (477 packets in 10 minutes, median gap 1.02 s, no bursts, no `0xFE95`). `burst` is 2–3 packets about 315–350 ms apart every 1.0–1.7 s, the pattern stock uses in pairing mode (below). `steady` is evenly spaced at the burst rate, to show whether bursting itself changes phone drain. Cadence on battery is not yet measured.

**ESPHome (`0xA051`).** Non-connectable (`ADV_NONCONN_IND`). Matches `esphome-qingping-cgdn1/packages/bthome_true.yaml`: interval 320–400 ms, payload rebuilt every 5 s, no packet ID, CO2 omitted while zero.
```
02 01 06 15 16 51 A0 40 01 5E 02 CA 08 03 E0 10 0D 0C 00 0E 13 00 12 79 04
```

### 5.2 Scenarios
- `steady`: small CO2/PM/temperature jitter every 5 s.
- `alert-spike`: baseline, CO2 above warning then critical, recovery.
- `absent` / `duty-cycle`: stop advertising, to exercise idle sleep and companion wake.
- `replay`: CSV or JSONL, once or looped.

### 5.3 Comparisons

A/B means **current code** against **current code with one optimization reverted**, both `benchmark` builds. No historical tags. Keep each revert on its own short-lived branch, rebased on `main`. The service refactor moved this code, so each revert is a hand edit.

| Optimization | Commit | How to compare |
| :--- | :--- | :--- |
| Offloaded scan batching | `5bd2248` | revert branch |
| Conditional `0xFE95` filter | `3374aa9` | revert branch |
| Background watchdog back-off | `7dc12dc` | revert branch; works on a stationary bench |
| Ring-buffer write buffering | `1641066` | revert branch |
| Caching, hot-path changes | `850dadc` | revert branch |
| Trip step/GNSS batching | `7dc12dc` | later test; needs movement |

Separately, compare the **Balanced** and **Max Samples** settings on one build. This tells users what the setting costs. It changes scan mode and batching together, so it does not isolate any one commit.

### 5.4 Method
- Phone unplugged, screen off, same settings, same starting charge range, Developer Mode off.
- Runs of several hours; alternate A and B; at least three runs each.
- Include a control run with the app force-stopped.
- At the start: `dumpsys batterystats --reset`, take snapshots, then turn wireless debugging off (or unplug USB). Reconnect only at the end for `dumpsys batterystats`, `battery` and `bluetooth_manager`.
- Capture rate: compare the app's exported samples with the fixture's log. `run-as` (and so `analyze-hw-trace --pull`) does not work on `benchmark`; if the diagnostic log is needed, share it from the app after the run.

### 5.5 Logging
Append one JSON line per value change and per advertising start/stop (timestamp, persona, scenario, values, PDU hex). Keep `btmon` captures. Rotate by size, with a budget of tens of GB.

### 5.6 Acceptance
- An over-the-air capture (phone HCI snoop log or a separate sniffer) shows only alias identifiers, correct PDUs, advertising types and cadence, with no gap when values change. The Pi's own `btmon` shows commands sent to the controller, not what was transmitted.
- Fixture log timestamps are only trusted after network time has synced: the Pi has no battery-backed clock and starts on a stale date.
- The production app on a second phone shows nothing, including in the companion picker.
- The `benchmark` build decodes both personas, batches in the background, and sleeps and wakes under `duty-cycle`.
- Companion linking and presence wake work with packets that carry no name, for both advertising types.

## 6. Phase 2: stock behaviour and upgrade

Build from the firmware notes (`docs/hardware_observations.md`) and real captures, not from the app's parser or planner code.

**Status, 26 December 2026:** pairing and offline provisioning are implemented (`airslice-beacon pairing`, `configured`, `wifi ok|fail`) and AndroidAQL's `benchmark` build provisioned the fixture unaided. The upgrade (§6.3) is implemented, with replies recorded from the real unit; an image whose project name is not `miio_app` switches the fixture to ESPHome. Where this section differs from the captures, the captures are newer, and `docs/hardware_observations.md` holds the conclusions.

### 6.1 States
| State | Advertising | Leaves when |
| :--- | :--- | :--- |
| Setup (`0x0A`, `0x8A` while provisioning) | telemetry, `0xFE95` alias, connectable GATT | MQTT server set after auth, giving `0x88`; or a timer |
| Configured (`0x88`) | telemetry, connectable GATT | `11 01` returns it to `0x0A`; upgrade succeeds |
| Off (`0x08` zero frame first) | none | simulated touch-bar hold (CLI) |
| ESPHome | BTHome only, no Qingping GATT | factory reset (CLI) |

Timers: about 603 s from entering setup or from the end of any connection, 1797.0 s ceiling in setup (corrected 28 December; `fixture/airslice_beacon/stock.py` has the current values).

### 6.2 GATT
Standard services first: `0x1800` with device name `AirSlice TestMonitor`; `0x180A` with firmware `4.8.5`, model `CGDN1`, hardware `0001` (the app reads firmware around an upgrade).

Then service `22210000-554a-4546-5542-46534450464d`, three write/notify pairs. Frames are `[len][cmd][payload]`, chunked writes reassembled by length. Implement auth (`11 01`, `11 02`), time sync (`05 09`), the Pair B commands the app uses (Wi-Fi set, MQTT set, history type, scan, MAC) and upgrade (`cmd 03`), including unauthorized replies.

### 6.3 Upgrade
- Require the simulated network to be online.
- Perform a real HTTP fetch of the given URL. Follow no redirects; require `Content-Length`; verify the CRC-32 trailer as `esphome-qingping-cgdn1/tools/cgdn1_append_crc.py` produces it.
- Report `02 03 <val>`: progress at 1% and every 5%, `64` complete; errors `FF` network, `FE` URL, `FC` connect, `FB` length, `FA` CRC or write.
- Reproduce the observed `https://` failure (drop and reboot into stock).
- Never flash anything. Stock appears to check only the CRC, so also check the ESP32 image header and size, and warn when stock would accept an image that would not boot.
- Fetch only from private LAN addresses.
- On success, switch to the ESPHome persona.

### Measured pairing sequence
One stock 4.8.5 unit, 26 December 2026, active scans from the Pi.

**Clean entry** (`captures/stock-4.8.5-pairing2-pi-active.txt`; no app connecting):

| Phase | On air |
|---|---|
| Entry | About 2.5 s silent, then `0xFE95` alone for about 1 s, counter starting at `00` |
| Pairing (`0x0A`), 2.0 s cycle | 3 `0xFDCD` packets 0.33 s apart, then about 1 s of `0xFE95` packets 0.125 s apart |
| First 6 s of pairing | CO2 reported as zero; other values normal |
| Duration, nothing connecting | About 601 s from the first packet, then silence, with no closing all-zero packet received (`captures/stock-4.8.5-pairing3-pi-passive.txt`, passive scan running about 29 minutes longer) |

**Exit** (`captures/stock-4.8.5-pairing-pi-active.txt`): about 5 s of silence, then `0x8A` for about 2 s (packets 30–120 ms apart), then `0x88` with all values zero for about 2 s and CO2 zero for about 6 s. An AirSlice install was active during the first of these captures. This matches the offline provisioning sequence in `docs/hardware_observations.md` §6.4 (`0x8A` to `0x88` via Pair B `b_mqtt`), so that install provisioning it is the likely cause (inferred; the connection was not observed).

The name stays in the scan response throughout. The `0xFE95` data is `30 58 | 3D 0C | counter | own address, reversed | 1D BA 79`; the counter rises once per cycle. It carries the on-air address, while `0xFDCD` carries that address minus 2.

**How pairing ends without provisioning:** about 603 s after entering setup, or after the end of any
connection, even one that only reads. Then about 1.7 s of silence, one all-zero `0x08` frame, and nothing
more. A 1797 s ceiling applies besides (from `docs/hardware_observations.md`, not re-measured here).

## 7. Virtual radio (after Phase 2 works on the Pi)

Run the same device model against the Android emulator through [Bumble's netsim transport](https://google.github.io/bumble/platforms/android.html), with real identifiers, for repeatable automated tests. Plan on a standalone `google_apis` or `aosp` emulator, not the Gradle managed `aosp-atd` devices, unless those are shown to work. Not used for battery figures.

## 8. Unverified, to try before relying on it
- The Pi 400 controller, driven by Bumble, produces the burst cadence with both advertising types, and in Phase 2 can alternate telemetry and `0xFE95` advertising while accepting connections.
- The emulator supports what the tests need through netsim.

## 9. Before flashing any stock unit
- Take a full flash dump (probably needs opening the case for serial access). Only the app image exists today.
- Capture full Bluetooth traffic of setup and upgrade, advertising addresses and cadence, with screen photos.
- Turn those captures into the fixture's reference tests.

## 10. Order of work
1. AndroidAQL Phase 1 commits (§3).
2. Fixture Phase 1, then the §5.6 checks.
3. Battery measurements.
4. Phase 2.
