"""Setup, token and Wi-Fi cases against the private simulator: python3 wifi_sim.py [case ...]"""
import json, secrets
import rig, simulator
from rig import expect

NETWORK = {"wifi_ssid": "RigNet", "wifi_password": "rigpassword1"}   # invented
sim = rig.Simulator()
ADDRESS = None


def simulator_token():
    return json.loads(rig.host(f"sudo cat {rig.REMOTE}/run/state.json")).get("token")


def is_set_up():
    return sim.status()["mode"] == "configured"


def set_up(app):
    """Automatic setup from pairing mode."""
    sim.reset(mode="pairing")
    at = app.start(strategy="AUTO_OFFLINE_SETUP")
    if not rig.wait(is_set_up, 40):
        raise AssertionError("setup did not finish")
    expect("saved token matches the simulator's", rig.token(ADDRESS), simulator_token())
    return at


def configured(app, token, **faults):
    """A configured simulator the app has heard, with automatic setup off."""
    sim.reset(mode="configured", token=token, wifi_connected=True)  # off Wi-Fi, any connection reopens setup
    if faults:
        sim.faults(**faults)
    at = app.start(strategy="NONE_PASSIVE")
    if not app.hear(["0x88"], at):
        raise RuntimeError("the app heard no 0x88 packet")


def saved():
    return rig.token(ADDRESS) or rig.sys.exit("no saved token for the simulator yet; run the setup case first")


def change(app, result, frames, kept=True):
    before, seq, at = rig.token(ADDRESS), sim.latest(), app.mark()
    app.send(**NETWORK)
    expect("result", app.wifi_result(at), result)
    expect("first frames", sim.frames(seq)[:len(frames)], frames)
    expect("token kept", rig.token(ADDRESS) == before, kept)
    return sim.frames(seq)


def setup(app):
    set_up(app)


def change_after_setup(app):
    set_up(app)
    change(app, "joined", ["a:02"])


def change_on_dead_link(app):
    """Ask while the phone still holds the link the simulator dropped at the end of setup."""
    for _ in range(5):  # sometimes the phone notices the loss first
        sim.reset(mode="pairing")
        at = app.start(strategy="AUTO_OFFLINE_SETUP")
        if not app.hear_setup_finish(at):
            raise AssertionError("setup did not finish")
        asked = app.mark()
        change(app, "joined", ["a:02"])
        if app.hit_dead_link(asked):
            return
    raise RuntimeError("inconclusive: the phone noticed the loss first, five times")


def change_all_zero(app):
    """The token must be chosen while only all-zero 0x88 packets have been heard."""
    simulator.start(20)
    try:
        at = set_up(app)
        if not app.hear(["0x88"], at, every=0.3):
            raise RuntimeError("the app heard no 0x88 packet")
        asked = app.mark()
        change(app, "joined", ["a:02"])
        write = next(e["ts_ms"] / 1000 for e in app.log(asked) if e["event"] == "GATT_CHAR_WRITE")
        heard = [p for p in app.packets(at) if p[1] == "0x88" and p[0] < write]
        if not all(zero for _, _, zero in heard):
            raise RuntimeError("inconclusive: a normal packet arrived before the token was sent")
    finally:
        simulator.start()


def change_saved_token(app):
    configured(app, saved())
    change(app, "joined", ["a:02"])


def change_stale_token(app):
    configured(app, secrets.token_hex(16))
    expect("frames sent", change(app, "auth_rejected", ["a:02"]), ["a:02"])


def change_no_token(app):
    """Forgets only the simulator's token, then sets the simulator up again to restore one."""
    saved()
    app.stop()
    name = ADDRESS.replace(":", "")
    before = rig.private("cat", rig.TOKENS).splitlines()
    rig.adb("shell", "run-as", rig.PACKAGE, "sed", "-i", f"/{name}/d", rig.TOKENS)
    expect("other tokens untouched", rig.private("cat", rig.TOKENS).splitlines(), [l for l in before if name not in l])
    try:
        configured(app, secrets.token_hex(16))
        expect("frames sent", change(app, "no_saved_token", []), [])
    finally:
        set_up(app)


def change_join_fails(app):
    configured(app, saved(), wifi_fail=True)
    change(app, "timeout", ["a:02"])
    expect("mode", sim.status()["mode"], "configured")


def change_in_setup_mode(app):
    sim.reset(mode="pairing")
    at = app.start(strategy="NONE_PASSIVE")
    if not app.hear(["0x0A"], at):
        raise RuntimeError("the app heard no setup packet")
    change(app, "joined", ["a:01", "a:02"], kept=False)
    if not rig.wait(is_set_up, 45):
        raise AssertionError("the simulator never left setup mode")
    expect("saved token matches the simulator's", rig.token(ADDRESS), simulator_token())


def prepare(app):
    global ADDRESS
    if not simulator.ready():
        rig.sys.exit("start the private simulator first: python3 simulator.py start")
    ADDRESS = sim.call("info")["address"].split("/")[0]
    expect("simulator identifiers", sim.call("info")["service_uuids"], ["a060", "a061", "a065"])


if __name__ == "__main__":
    rig.main({f.__name__: f for f in (setup, change_after_setup, change_on_dead_link, change_all_zero, change_saved_token, change_stale_token,
                                      change_no_token, change_join_fails, change_in_setup_mode)}, prepare)
