# Device tests

Hand-run tests of a development build of the app over real Bluetooth, against a private copy of
the fixture or a real monitor. They are the starting point for the release suite described in
`../integration_test_spec.md`.

## Test host

Any Linux machine in Bluetooth range with an adapter Bumble can take over exclusively, SSH access and
passwordless `sudo`. The scripts assume the fixture is installed as in this repository's Nix
configuration. For another setup, adapt the files in `host/`:

- the start scripts: the tool path, the adapter (`hci0`) and the normal fixture's service name
- `launch.py`: it finds the fixture's Python packages through its Nix wrapper; with `bumble` already
  importable, run the scripts directly instead


## Settings

| Variable | Meaning |
|---|---|
| `RIG_HOST` | SSH destination of the test host, such as `user@test-host` |
| `RIG_SSH` | Extra ssh options, such as `-S /path/to/control.sock` to share one connection |
| `RIG_PHONE` | adb serial, when several devices are attached |
| `RIG_MONITOR` | Bluetooth address of the real monitor |
| `RIG_WIFI_FILE` | Real-monitor checks: file on the test host with network name, then password |

Run everything from this folder, inside `nix develop`. Building needs `ANDROID_HOME` and `JAVA_HOME`. The first time, start the installed test app once by
hand, grant its Bluetooth permissions, and turn on developer mode; its event log is empty without it.

## Against the simulator

    python3 build_app.py sim --install        # this checkout; name another folder first to test that
    python3 simulator.py start
    python3 wifi_sim.py                       # tokens and Wi-Fi: every case, or name some
    python3 app_sim.py                        # telemetry, upgrades, lost links: about 8 minutes
    python3 simulator.py stop

Run `setup` first after installing: later cases need a saved token. `simulator.py` turns the normal
fixture off while it runs. The upgrade cases serve made-up images from the test host itself
(`host/serve_images.py`); nothing real is flashed. A failure prints a timeline and saves the app's log in `results/`.

## Does the simulator match the monitor?

`fixture/airslice_beacon/sessions.py` holds scripted sessions: what to send, how to end, how long to
listen. The same script runs against the monitor and against the simulator.

- **Recorded reference:** `fixture/tests/stock-4.8.5-sessions.json` holds what the monitor did, with no
  address, token, network name or reading in it. Raw recordings stay in `captures/`, outside git.
- **Automatic check:** `fixture/tests/test_sessions.py` replays every session on the simulator over a
  virtual link and compares. It needs no hardware. Run it after any change to the simulator.

To add a session, add it to `SESSIONS`, record it, and rebuild the reference:

    python3 record_sessions.py SESSION...           # on the monitor, about a minute each
    cd ../fixture
    python3 -m airslice_beacon.compare build ../captures/sessions tests/stock-4.8.5-sessions.json
    python3 -m unittest tests.test_sessions

Sessions named `*_vanish*` cut the test host's radio, so the monitor sees its client disappear as if
a phone had gone out of range.

Record each session at least twice: one run cannot show what varies. The recorder uses the test app's
saved token, so the app stays paired, and it sets the monitor up again by itself where a session needs
normal mode. It can also reach setup mode without the touch bar: see `reopen_setup` below.

## Against a real monitor

    python3 build_app.py real --install
    python3 real_monitor.py change
    python3 real_monitor.py setup_then_change   # after a 7-second touch-bar hold

- **Uninstalling the test app loses the monitor's token.** The monitor then needs a touch-bar hold and
  a new setup before its Wi-Fi or firmware can be changed.
- **Setup mode without the touch bar:** when a monitor in normal mode is not on Wi-Fi, ending any
  Bluetooth connection, even one that sent nothing, returns it to setup mode about 3 s later. On Wi-Fi it
  stays in normal mode. So `reopen_setup` works after an offline setup or a failed join, and otherwise
  needs a wrong password first (`record_sessions.py normal_wrong_wifi`).

`host/setup_timers.py` measures how long setup mode lasts, with the test host as the client.
`host/rehearse_setup_timers.py` runs it against the fixture on a virtual link, with short timers.

## What goes wrong

- **Another AirSlice build sets the device up first.** Any build that accepts test beacons does this to
  the normal fixture, even in the background. Hence the separate app ID and identifiers.
- **The test app does it too.** With automatic setup on, a running app sets up a monitor seconds after a
  touch-bar hold. The tools stop the app when they finish.
- **Android stops reporting packets** to an app that starts scanning more than five times in 30 s. Its
  log looks healthy, but nothing is heard. `App.start` waits when needed.
- **Commands are not delivered while the phone sleeps.** `App.send` wakes it.
- **A connection can change the monitor's mode.** See "Setup mode without the touch bar". A test that
  expects a monitor or simulator to stay in normal mode must start with it on Wi-Fi.
- **A silent disconnect depends on the adapter.** The simulator cuts its power by detaching its driver.
  Check that the phone logs `CONNECTION_TIMEOUT (0x08)`, not `REMOTE_USER_TERMINATED_CONNECTION (0x13)`:
  `adb logcat -d | grep "ISO disconnection"`.
- **Packets from the previous state** can arrive after a reset. Wait for the change of state, not just for
  a packet of the kind wanted; `App.hear_setup_finish` does.
- **The app chooses its token from the last packet it heard,** so a pass proves little unless you know
  what that was. `change_all_zero` checks it.

## Secrets

Keep network passwords and tokens out of this repository, which Nix copies into its world-readable store.
The fixture's `.btsnoop` files contain any password sent to the fixture. `results/` is ignored by git
because the app's log names the network.
