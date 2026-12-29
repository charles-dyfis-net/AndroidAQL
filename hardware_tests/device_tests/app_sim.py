"""Telemetry, upgrades and link loss against the private simulator: python3 app_sim.py [CASE...]

Needs simulator.py started and the "sim" test app installed. Run wifi_sim.py setup first after
installing it: most cases need a saved token.
"""
import contextlib, hashlib, subprocess, sys
import rig
import wifi_sim as w
from rig import expect

sys.path.insert(0, str(rig.pathlib.Path(__file__).parent / "host"))
import serve_images as images

URL = f"http://127.0.0.1:{images.PORT}"  # as seen by the simulator, which fetches it
VALUES = {"co2_ppm": 1234, "pm25_ugm3": 21, "pm10_ugm3": 34, "temp_c": 19.5, "humidity_pct": 55.5}


@contextlib.contextmanager
def serving():
    server = subprocess.Popen([*rig.ssh_command(), f"python3 {rig.REMOTE}/serve_images.py"],
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
    try:
        expect("image server", server.stdout.readline().strip(), "ready")
        yield
    finally:
        server.stdin.close()
        server.wait(10)


def events(app, name, after):
    return [e for e in app.log(after) if e["event"] == name]


def bthome(app, after):
    """The app logs both formats alike; an unencrypted BTHome v2 packet starts with 40."""
    return [e for e in events(app, "BLE_ADV_FDCD", after) if e["raw_hex"].startswith("40")]


def telemetry(app):
    w.sim.reset(mode="configured", wifi_connected=True, values=VALUES)
    at = app.start(strategy="NONE_PASSIVE")
    got = rig.wait(lambda: events(app, "BLE_ADV_FDCD", at), 30) or [{}]
    expect("values", {k: got[-1].get(k) for k in VALUES}, VALUES)
    expect("connections", events(app, "GATT_CONNECTION_STATE", at), [])


def telemetry_esphome(app):
    w.sim.reset(mode="configured", wifi_connected=True, values=VALUES)
    w.sim.call("command", {"action": "persona", "value": "esphome"})
    at = app.start(strategy="AUTO_OFFLINE_SETUP")
    got = rig.wait(lambda: bthome(app, at), 30) or [{}]
    expect("values", {k: got[-1].get(k) for k in VALUES}, VALUES)
    rig.time.sleep(10)
    expect("connections", events(app, "GATT_CONNECTION_STATE", at), [])


def request(app, path, **state):
    """Ask a configured simulator for an upgrade; return the app's last word and where the simulator's events begin."""
    token = w.saved()
    w.sim.reset(mode="configured", token=token, **{"wifi_connected": True, **state})
    at = app.start(strategy="NONE_PASSIVE")
    if not app.hear(["0x88"], at):
        raise RuntimeError("the app heard no 0x88 packet")
    seq, asked = w.sim.latest(), app.mark()
    app.send(ota_url=path if "://" in path or "/" not in path else URL + path)
    final = lambda: [e for e in events(app, "DEV_OTA_STATUS", asked) if e["state"] != "progress"]
    last = (rig.wait(final, 90) or [{"state": None}])[0]
    return last, events(app, "DEV_OTA_STATUS", asked), seq, asked


def upgrade(app, name):
    with serving():
        last, statuses, seq, asked = request(app, "/" + name)
        expect("result", last["state"], "complete")
        steps = [e["progress_pct"] for e in statuses if e["state"] == "progress"]
        expect("progress", steps, [1, *range(5, 100, 5)])
        # The simulator logs this a second after the app hears that the upgrade is complete.
        done = rig.wait(lambda: [e for e in w.sim.call(f"events?after={seq}")["events"] if e["event"] == "upgrade_result"], 15)
        expect("image received", (done or [{}])[0].get("sha256"), hashlib.sha256(images.FILES["/" + name]).hexdigest())
        first = [f"{e['channel'].lower()}:{e['command']:02x}" for e in w.sim.call(f"events?after={seq}")["events"] if e["event"] == "frame"][:1]
        expect("first frame", first, ["a:02"])
    return asked


def upgrade_to_esphome(app):
    asked = upgrade(app, "esphome.bin")
    if not rig.wait(lambda: bthome(app, asked), 40):
        raise AssertionError("no BTHome telemetry heard after the upgrade")
    expect("persona", w.sim.status()["persona"], "esphome")


def upgrade_to_stock(app):
    asked = upgrade(app, "stock.bin")
    done = next(e["ts_ms"] / 1000 for e in events(app, "DEV_OTA_STATUS", asked) if e["state"] == "complete")
    if not rig.wait(lambda: [p for p in app.packets(asked) if p[0] > done + 2 and p[1] == "0x88" and not p[2]], 40):
        raise AssertionError("no 0x88 telemetry heard after the upgrade")


def upgrade_errors(app):
    with serving():
        for code, path, state in ((0xFF, "/esphome.bin", {"wifi_connected": False}), (0xFE, "notaurl", {}),
                                  (0xFC, "http://127.0.0.1:9/x", {}), (0xFB, "/nolength", {}),
                                  (0xFA, "/bad.bin", {}), (0xFA, "/missing", {})):
            last, *_ = request(app, path, **state)
            expect(f"{path} {state or ''}", (last["state"], last.get("raw_val")), ("rejected", code))


def upgrade_refused_in_setup_mode(app):
    w.sim.reset(mode="pairing")
    at = app.start(strategy="NONE_PASSIVE")
    if not app.hear(["0x0A"], at):
        raise RuntimeError("the app heard no setup packet")
    seq, asked = w.sim.latest(), app.mark()
    app.send(ota_url=URL + "/esphome.bin")
    refused = rig.wait(lambda: events(app, "DEV_OTA_REFUSED", asked), 15) or [{}]
    expect("reason", refused[0].get("reason"), "not_in_0x88_mode")
    rig.time.sleep(5)
    expect("frames sent", w.sim.frames(seq), [])


def link_lost_in_setup(app):
    """The monitor vanishes partway through automatic setup; the app must finish it by itself."""
    w.sim.reset(mode="pairing")
    w.sim.faults(drop_after="b:08")
    seq = w.sim.latest()
    at = app.start(strategy="AUTO_OFFLINE_SETUP")
    lost = lambda: [e for e in w.sim.call(f"events?after={seq}")["events"] if e.get("cause") == "drop_after"]
    if not rig.wait(lost, 30):
        raise RuntimeError("the link was never dropped")
    began = rig.time.monotonic()
    if not rig.wait(w.is_set_up, 260):
        raise AssertionError("setup was not finished after the link was lost")
    took = rig.time.monotonic() - began
    print(f"      set up {took:.0f} s after the link was lost")
    if took > 60:  # retry_sec is 5; the 210 s keep-alive interval would also get there in the end
        raise AssertionError(f"the app took {took:.0f} s to start setup again")
    expect("saved token matches the simulator's", rig.token(w.ADDRESS), w.simulator_token())


def off_wifi_connection(app):
    """Any connection off Wi-Fi reopens setup mode; with automatic setup on, the app repairs that."""
    w.sim.reset(mode="configured", token=w.saved(), wifi_connected=False)
    at = app.start(strategy="AUTO_OFFLINE_SETUP")
    if not app.hear(["0x88"], at):
        raise RuntimeError("the app heard no 0x88 packet")
    seq = w.sim.latest()
    app.send(gatt_script="b:0108")
    reopened = lambda: [e for e in w.sim.call(f"events?after={seq}")["events"] if e["event"] == "mode" and e["mode"] == "pairing"]
    if not rig.wait(reopened, 40):
        raise RuntimeError("the simulator never returned to setup mode")
    if not rig.wait(w.is_set_up, 60):
        raise AssertionError("the app did not set it up again")
    expect("saved token matches the simulator's", rig.token(w.ADDRESS), w.simulator_token())


if __name__ == "__main__":
    rig.main({f.__name__: f for f in (telemetry, telemetry_esphome, upgrade_to_esphome, upgrade_to_stock, upgrade_errors,
                                      upgrade_refused_in_setup_mode, link_lost_in_setup, off_wifi_connection)}, w.prepare)
