"""Checks on a real monitor, with the "real" test app: python3 real_monitor.py CASE

  change              change Wi-Fi from normal mode with the saved token
  setup_then_change   from setup mode: automatic setup, then a Wi-Fi change at the first 0x88 packet
  reopen_setup        try to return to setup mode without the touch bar

Needs RIG_MONITOR. Network details come from a two-line file on the test host (name, password), by default
~/device-tests/wifi.txt; RIG_WIFI_FILE names another. They are never printed.
"""
import os, time
import rig
from rig import expect

ADDRESS = rig.setting("RIG_MONITOR")


def network():
    name, password = rig.host("cat " + os.environ.get("RIG_WIFI_FILE", rig.REMOTE + "/wifi.txt")).splitlines()[:2]
    return {"wifi_ssid": name, "wifi_password": password}


def request(app):
    details = network()
    before, at = rig.token(ADDRESS), app.mark()
    app.send(**details)
    result = app.wifi_result(at)
    log, secret = rig.private("cat", rig.LOG).lower(), details["wifi_password"]
    expect("password in the app's log", secret.lower() in log or secret.encode().hex() in log, False)
    expect("result", result, "joined")
    expect("token kept", rig.token(ADDRESS) == before, True)
    time.sleep(10)
    expect("last mode heard", app.packets(at)[-1][1], "0x88")


def change(app):
    at = app.start(strategy="NONE_PASSIVE")
    if not app.hear(["0x88"], at):
        raise RuntimeError("no 0x88 packet heard; nothing sent")
    request(app)


def setup_then_change(app):
    before = rig.token(ADDRESS)
    at = app.start(strategy="AUTO_OFFLINE_SETUP")
    if not app.hear(["0x0A", "0x8A"], at, 45, 0.3):
        raise RuntimeError("the monitor is not in setup mode; nothing sent")
    if not app.hear_setup_finish(at, 45):
        raise AssertionError("setup did not finish")
    expect("new token saved", rig.token(ADDRESS) != before, True)
    try:
        request(app)
    finally:
        print(app.describe(at))


def reopen_setup(app):
    """Works only while the monitor is off Wi-Fi: see README.md. The refused token is never saved."""
    before = rig.token(ADDRESS)
    at = app.start(strategy="NONE_PASSIVE")
    if not app.hear(["0x88"], at):
        raise RuntimeError("no 0x88 packet heard; nothing sent")
    app.send(gatt_script="a:1101")
    if not app.hear(["0x0A"], at, 40):
        raise AssertionError("still not in setup mode, so it is on Wi-Fi: see README.md, or hold the touch bar for about 7 s")
    expect("token kept", rig.token(ADDRESS) == before, True)


if __name__ == "__main__":
    if len(rig.sys.argv) != 2:
        rig.sys.exit(__doc__)
    rig.main({f.__name__: f for f in (change, setup_then_change, reopen_setup)})
