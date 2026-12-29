# Release integration tests: fixture control API and first test list

Status: third draft (28 December 2026), updated after testing random tokens and Wi-Fi changes on the fixture and a real monitor. The control API, silent link loss and app changes are built. `device_tests/` holds working hand-run versions of nearly every test below, to be moved into the suite.

## Goal

A suite, separate from the unit tests and run by hand before tagging a release, that exercises AndroidAQL against the fixture over real Bluetooth, without SSH.

```
test runner (developer's computer) --adb--> dev phone (benchmark build)
        |                                        |  Bluetooth LE
        +------------HTTP, wired LAN-------> Fixture host (Linux)
        <-----------HTTP, firmware files----------+
```

The API is part of the fixture in `fixture/`. The suite is not written yet; until it is, run `device_tests/` by hand.

## Fixture control API

HTTP/1.1 with JSON bodies, port 8737, inside the existing daemon.

**Access.** Every request carries `Authorization: Bearer <token>`. The fixture generates the token on first boot; the developer copies it off once over SSH. This adds no build input. Plain HTTP means the token prevents accidents, not eavesdropping.

| Request | Purpose |
|---|---|
| `GET /v1/info` | API version, fixture build, Bluetooth address, advertised service UUIDs and name |
| `GET /v1/status` | What `airslice-beacon status` prints, including armed faults |
| `POST /v1/reset` | Return to a known state (below) |
| `POST /v1/command` | The existing control actions, same JSON as the CLI socket |
| `POST /v1/faults` | Arm a failure |
| `GET /v1/events?after=N&wait_s=S` | Events newer than `N`, waiting up to `S` seconds for one |

**Reset** takes `mode` (`configured` or `pairing`) and optional fixed sensor values. It drops any connection, cancels any upgrade, and clears the token, Wi-Fi state, faults, persona, cadence and scenario. For `configured` it can also set `token` (32 hex characters) and `wifi_connected`, so tests need no provisioning first. Off Wi-Fi, ending any connection returns the unit to setup mode, so a test that expects `0x88` to last sets `wifi_connected`. A `0x88` unit refuses a new token (`11 01`), so any test that connects to a configured fixture passes the token the app saved for it (see "Tokens"). Its reply carries the latest event number, taken after any events the reset itself caused.

**Events** are kept in memory. Each has a sequence number and `ts_ms`. A reply also gives `oldest` and `latest`, so the runner can tell if it missed some. Waiting is a long poll; there is no separate condition language. Events cover:

- connection and disconnection, with the reason or the fault that caused it
- the channel and command of every complete frame received, and every reply
- the Wi-Fi network name, MQTT host and port, and upgrade URL, but never passwords
- mode and persona changes
- upgrade progress and result, with the size and SHA-256 of what was received

**Faults**, each cleared by reset:

- `wifi_fail`: credentials get no reply (exists today as `wifi fail`); stays until cleared
- `network_gone`: the Wi-Fi network is switched off. The fixture is off Wi-Fi and joins get no reply. Clearing it puts a configured fixture that had working details back on Wi-Fi
- `auth_reject`: `11 02` answers `04 FF 02 01 00`; stays until cleared
- `drop_after`: names a frame as channel and command, such as `a:02` or `b:01`. On receiving it, the link goes silent with no reply. It fires once, so a retry succeeds.

**Still to add:** `zero_s`, how long all-zero packets last after setup. The app once misread these packets, and the bug could be reproduced reliably only by stretching them from 2 s to 20 s. `device_tests/host/private_simulator.py` does this by replacing a method; the API should offer it.

Upgrade errors need no fault switch. The suite causes them with what it serves, the URL it sends, or `wifi_connected: false`.

**Errors.** `401` bad token, `400` bad request, with a JSON `error` message.

## Test runner requirements

- Fail, never skip, if the phone, fixture or token is missing.
- Fail if `/v1/info` reports an API version the suite does not expect, or does not list the test identifiers (`0xA050`, `0xA051`, `0xA095`, "AirSlice TestMonitor").
- Start every test in this order: one `DEV_COMMAND` with `strategy=NONE_PASSIVE` and `dedup_fdcd=false`; reset the fixture; `reset_session_state=true`; then set the strategy the test needs. Resetting the app first lets it keep a `0x88` sample from the previous test.
- Check `DEV_STATE_RESET` before the first test: developer mode on, scanning, expected version.
- Stop the app after every run, including a failed one. Left running with automatic setup, it sets up any monitor that enters setup mode.
- Before restarting the app, wait until it has started scanning at most twice in the last 30 s. Android ignores a sixth start in that time, and the app then hears nothing and logs no error.
- For every request, check which packets the app had heard before acting: their flags, and whether they were all-zero. If that is not the state the test is about, report it as inconclusive, not passed.
- Keep the phone's screen on; commands are not delivered while it sleeps. A companion-device link draws a warning, and fails only the pairing expiry test, so the phone can stay set up for battery benchmarks.
- Find the address to serve files from by the route to the fixture, not a fixed value.
- Serve its own small synthetic images, with the CRC trailer. No real firmware is needed or committed.
- Assert on both sides: fixture events, and the app's `AndroidAQL_HW` log events.
- On failure, save both event streams.

## Tokens

The app creates a random token for each setup and saves it per monitor address, once the monitor accepts it. There is no default token to pass to the fixture.

- Run the pairing setup test first. It leaves the app and fixture sharing a token.
- To reset the fixture to `configured` with that token, read it from the app's private storage with `run-as` (debug builds), as `device_tests/rig.py` does. Never log it.
- For a stale token, reset the fixture with a different random one.
- For no saved token, remove only the fixture's entry, and set the fixture up again afterwards.

`run-as` does not work on a non-debuggable benchmark build. That build needs a developer command to set or clear the fixture's token, accepted only for test beacons. **Open question.**

## First tests

| Test | Passes when |
|---|---|
| Telemetry | The app logs the values set at reset |
| ESPHome telemetry | The app decodes BTHome values and opens no connection |
| Pairing setup | A pairing fixture ends up configured, and the app sees `0x88` |
| Pairing after `0x88` | Having logged `0x88`, the app still sets up the fixture when it enters pairing |
| Wi-Fi setup | The app reports connected |
| Wi-Fi failure | The app reports failure, the fixture ends up in `0x88`, and a second attempt succeeds |
| Wi-Fi change, saved token | From `0x88`, the app sends `11 02` and never `11 01`, reports connected, and keeps its token |
| Wi-Fi change, stale token | The app reports `auth_rejected`, sends nothing after `11 02`, and the fixture stays in `0x88` |
| Wi-Fi change, no saved token | The app reports `no_saved_token` and sends nothing |
| Wi-Fi change in setup mode | The app binds a new token, saves it and reports connected |
| Wi-Fi change, only all-zero `0x88` heard | As for a saved token |
| Wi-Fi change right after setup | A request that meets the dead link is retried and reports connected; see below |
| Connection while off Wi-Fi | After any connection to a `0x88` fixture that is off Wi-Fi, the app copes with its return to setup mode: with automatic setup on, it sets it up again |
| Authentication rejected | The app logs it and sends nothing more before disconnecting |
| Upgrade | Progress completes, and the fixture's SHA-256 matches the served file |
| Upgrade errors | The app reports rejection for `FF`, `FE`, `FC`, `FB` and `FA` |
| Upgrade outside `0x88` | After logging a `0x0A` advertisement, the app refuses without `force_ota` |
| Link lost mid-setup | Under automatic setup with `retry_sec=5` and `drop_after: "b:08"`, the app retries by itself and succeeds |

Opt-in because it takes ten minutes: pairing expiring with no connection. Other tests use real device timing.

### Link lost mid-setup

When a client vanishes partway through setup, the real unit goes back to setup mode on its own. With a
token already bound that takes about 5 s, beacons first; with none bound it is already advertising `0x0A`
when the recorder can hear again, about 2 s later. The fixture does the same (`setup_vanish_*` in the
recorded sessions). So the app can simply start again. `link_lost_in_setup` in `device_tests/app_sim.py` fails if that
takes more than 60 s. It took 17 s at AndroidAQL `2fb8133`. Earlier versions took about 220 s, because they counted
setup as done once the last write was queued, and then waited for the 210 s keep-alive interval.

### Wi-Fi change right after setup

After setup the unit goes silent without closing the link, and the phone may hold the dead link for
seconds. A request in that time used to vanish: nothing sent, retried or reported. The fixture reproduces
this (`change_on_dead_link` in `device_tests/wifi_sim.py`): the app fails without its retry and passes
with it, as it does on the real monitor.

A dropped link must be silent over real radio, not only on a virtual link. Resetting the controller is
not: it says goodbye first, and the phone logs `REMOTE_USER_TERMINATED_CONNECTION (0x13)`. The fixture
detaches the controller's driver instead, which cuts its power, and the phone then logs
`CONNECTION_TIMEOUT (0x08)` as with the real unit. The adapter must have a power line its driver
controls and be back within about 1.5 s, so check the phone's log on new hardware.

The phone sometimes notices the loss first. The test must check that the request really met a dead link,
and try again if not.

## Real monitor: a reference, not a release check

Releases are tested against the fixture only. The last monitor on stock firmware here will move to the
open firmware, and stock 4.8.5 has not changed in years, so one thorough set of recordings can stand in
for it. Everything therefore rests on the fixture matching those recordings:

- `fixture/tests/test_sessions.py` replays each recorded session and fails if the fixture differs in
  replies, order, how the link ends, or timing. It needs no hardware and runs with the unit tests.
- Before the upgrade, run the finished suite against both and resolve every difference.
- If a user reports behaviour the fixture does not show, record their trace as a new session.

`device_tests/real_monitor.py` stays for as long as a stock monitor is available.

## Needed first

All done. The wording below describes what was missing.

In the fixture:

1. **Silent link loss.** It disconnected cleanly; the real unit goes silent. `drop_after` and a faithful setup both need this.
2. The control API above.

In AndroidAQL:

3. **Rejected authentication.** Pair A replies are not read, so queued commands are sent regardless. Read them, log `GATT_AUTH_REJECTED`, clear the queue and disconnect. `11 02` also waits for its reply, ended by disconnection or a 10 s timeout that closes the link.
4. **Wi-Fi timeout.** No reply currently produces no event. Log `DEV_WIFI_CONFIG_STATUS` with `connected: false, reason: "timeout"`, and still send the offline MQTT setting.
5. **Interrupted setup.** Discovering services counts as done, so automatic retry waits 210 s after a dropped link. Count it done only when setup finishes.
6. **Session reset.** A developer command `reset_session_state` that disconnects and clears transient Bluetooth, GATT, cached-frame and demo state, keeping developer mode, permissions and token, then logs `DEV_STATE_RESET` with `developer_mode`, `ble_scanning`, `strategy`, `identifier_mode`, `version_name`, `has_companion_link` and `has_persisted_auth_token`.

## Limits

- The monitor rejoined by itself when its network came back (one run); how soon was not measured, and the fixture does it at once.
- An unexplained loss is recorded only as the client vanishing. A weak or lossy link is not modelled.
- The suite tests a build that accepts test service UUIDs, not the release APK.
- A pass shows the app works with the fixture's model of the device. Where the model is unmeasured, it proves less.

## Decisions

- **Wi-Fi failure:** the app still sends the offline MQTT setting, so the monitor ends up in a mode where it keeps broadcasting, and also reports the failure. The "Wi-Fi failure" test therefore expects a `0x88` fixture with Wi-Fi not connected. The real unit does the same (`normal_wrong_wifi_mqtt` in the recorded sessions).
- **One repository:** the fixture and these tests were developed separately and moved here on 29 December 2026, because the tests depend on app details that change with the app. The API version check still matters: the fixture on the test host is deployed separately and can be older than this checkout.
