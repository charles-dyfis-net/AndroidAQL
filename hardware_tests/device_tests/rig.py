"""Shared pieces: the phone (adb), the private simulator (HTTP over SSH) and the app's event log.

Settings, all environment variables:
  RIG_HOST       SSH destination of the test host, e.g. user@test-host (required)
  RIG_SSH      extra ssh options, e.g. "-S /path/to/control.sock"
  RIG_PHONE    adb serial; needed only when several devices are attached
  RIG_MONITOR  Bluetooth address of the real monitor (real_monitor.py only)
"""
import hashlib, json, os, pathlib, re, shlex, subprocess, sys, time

PACKAGE = "net.dyfis.androidaql.tokentest"
ACTIVITY = PACKAGE + "/io.github.androidaql.ui.DevCommandActivity"     # commands to MainActivity are ignored
LOG = "files/hw_bringup_trace.jsonl"
TOKENS = "shared_prefs/aql_qingping_bond.xml"
REMOTE = "device-tests"          # folder in that user's home
RESULTS = pathlib.Path(__file__).parent / "results"


def setting(name):
    return os.environ.get(name) or sys.exit(f"set {name}; see device_tests/README.md")


def run(command, check=True, **kw):
    done = subprocess.run(command, capture_output=True, text=True, timeout=60, **kw)
    if check and done.returncode:
        raise RuntimeError(f"{command[0]} failed: {(done.stderr or done.stdout).strip()[:300]}")
    return done.stdout


def ssh_command():
    return ["ssh", *shlex.split(os.environ.get("RIG_SSH", "")), setting("RIG_HOST")]


def host(command, **kw):
    return run([*ssh_command(), command], **kw)


def adb(*args, **kw):
    serial = os.environ.get("RIG_PHONE")
    return run(["adb", *(["-s", serial] if serial else []), *args], **kw)


def private(*args):
    """Read the test app's private storage (debug builds only)."""
    return adb("exec-out", "run-as", PACKAGE, *args)


def wait(check, seconds, every=1.0):
    end = time.time() + seconds
    while True:
        if result := check():
            return result
        if time.time() >= end:
            return None
        time.sleep(every)


def token(address):
    """The token the app saved for one monitor. Secret: print only short(token)."""
    found = re.search(rf'{address.replace(":", "").upper()}">([0-9a-fA-F]{{32}})<', private("cat", TOKENS))
    return found and found[1].lower()


def short(value):
    return value and hashlib.sha256(value.lower().encode()).hexdigest()[:8]


class Simulator:
    """The private simulator started by simulator.py."""
    def call(self, path, body=None):
        data = "" if body is None else " -X POST -d " + shlex.quote(json.dumps(body))
        reply = json.loads(host(f'curl -sS -H "Authorization: Bearer $(sudo cat {REMOTE}/run/token)"{data} localhost:8738/v1/{path}'))
        if "error" in reply:
            raise RuntimeError(reply["error"])
        return reply

    def status(self): return self.call("status")
    def reset(self, **state): return self.call("reset", state)["latest"]
    def faults(self, **faults): return self.call("faults", faults)
    def latest(self): return self.call("events?after=0")["latest"]
    def frames(self, after):
        return ["%s:%02x" % (e["channel"].lower(), e["command"]) for e in self.call(f"events?after={after}")["events"]
                if e["event"] == "frame"]


class App:
    """The test build. Used as a context manager, so it is always stopped afterwards."""
    def __enter__(self): return self
    def __exit__(self, *_): self.stop()

    def stop(self): adb("shell", "am", "force-stop", PACKAGE)

    def log(self, after=0):
        return [json.loads(line) for line in private("cat", LOG).splitlines()[after:] if line.startswith("{")]

    def mark(self): return len(private("cat", LOG).splitlines())

    def start(self, **command):
        """Restart the app. Android refuses a sixth scan start within 30 s and then hears nothing."""
        self.stop()
        recent = [e["ts_ms"] / 1000 for e in self.log() if e["event"] == "BLE_SCAN_STARTED"][-2:]
        if len(recent) == 2:
            time.sleep(max(0, min(32, recent[0] + 32 - time.time())))
        at = self.mark()
        self.send(**{"retry_sec": 5, "dedup_fdcd": False, **command})
        return at

    def send(self, **extras):
        """Send a DEV_COMMAND. It is not delivered while the phone is asleep."""
        if "Awake" not in adb("shell", "dumpsys power | grep mWakefulness="):
            adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
            time.sleep(1)
        command = ["am", "start", "--activity-clear-top", "--activity-single-top",
                   "-a", "net.dyfis.androidaql.DEV_COMMAND", "-n", ACTIVITY]
        for key, value in extras.items():
            kind = {bool: "--ez", int: "--ei"}.get(type(value), "--es")
            command += [kind, key, shlex.quote(str(value).lower() if kind == "--ez" else str(value))]
        adb("shell", " ".join(command))

    def packets(self, after=0):
        """(time in s, flags, all_zero) for each telemetry packet heard."""
        out = []
        for e in self.log(after):
            if e["event"].startswith("BLE_ADV_FDCD") and "frame_ctrl_hex" in e:
                values = bytes.fromhex(e["raw_hex"])[8:]
                out.append((e["ts_ms"] / 1000, e["frame_ctrl_hex"], not any(values[2:6] + values[8:12] + values[14:16])))
        return out

    def hear(self, flags, after, seconds=30, every=1.0):
        return wait(lambda: next((p for p in self.packets(after) if p[1] in flags), None), seconds, every)

    def hear_setup_finish(self, after, seconds=60):
        """The first 0x88 after a setup packet. One before it is left over from an earlier state."""
        def check():
            packets = self.packets(after)
            begun = next((i for i, p in enumerate(packets) if p[1] in ("0x0A", "0x8A")), len(packets))
            return next((p for p in packets[begun:] if p[1] == "0x88"), None)
        return wait(check, seconds, 0.1)

    def hit_dead_link(self, after):
        """Whether the first connection after this point was already dead: lost before anything was written."""
        for e in self.log(after):
            if e["event"] == "GATT_CHAR_WRITE":
                return False
            if e["event"] == "GATT_CONNECTION_STATE" and e.get("new_state") == 0 and e.get("status"):
                return True
        return False

    def wifi_result(self, after, seconds=50):
        """'joined', a failure reason, or None when the app reported nothing."""
        found = wait(lambda: [e for e in self.log(after) if e["event"] == "DEV_WIFI_CONFIG_STATUS"], seconds)
        return found and ("joined" if found[0]["connected"] else found[0].get("reason", "failed"))

    def describe(self, after):
        """What happened, for reading: modes heard, then connections, writes and results."""
        start, last, lines = None, None, []
        for e in self.log(after):
            t = e["ts_ms"] / 1000
            start = start or t
            text = None
            if e["event"].startswith("BLE_ADV_FDCD") and "frame_ctrl_hex" in e:
                values = bytes.fromhex(e["raw_hex"])[8:]
                now = (e["frame_ctrl_hex"], not any(values[2:6] + values[8:12] + values[14:16]))
                if now != last:
                    text = f"packets {now[0]}" + (" all-zero" if now[1] else "")
                last = now
            elif e["event"] in ("GATT_CONNECTION_STATE", "GATT_CHAR_WRITE", "GATT_AUTH_REJECTED", "GATT_AUTH_TIMEOUT",
                                "DEV_WIFI_CONFIG_QUEUED", "DEV_WIFI_CONFIG_STATUS", "GATT_SESSION_SUMMARY"):
                text = e["event"] + " " + " ".join(f"{k}={e[k]}" for k in
                    ("new_state", "status", "step", "connected", "reason", "disconnect_status") if k in e)
            if text:
                lines.append(f"  {t - start:6.1f} s  {text}")
        return "\n".join(lines)


def main(cases, setup=None):
    """Run the named cases (all when none are named) and exit non-zero if any fails."""
    names = sys.argv[1:] or list(cases)
    if unknown := set(names) - set(cases):
        sys.exit(f"unknown: {', '.join(unknown)}; choose from {', '.join(cases)}")
    failed = 0
    with App() as app:
        if setup:
            setup(app)
        for name in names:
            at, problem = app.mark(), None
            try:
                cases[name](app)
            except Exception as error:
                problem = str(error) or repr(error)
            print(f"{'FAIL' if problem else 'PASS'}  {name}" + (f": {problem}" if problem else ""), flush=True)
            if problem:
                failed += 1
                RESULTS.mkdir(exist_ok=True)
                path = RESULTS / time.strftime(f"%Y%m%d-%H%M%S-{name}.jsonl")
                path.write_text("".join(json.dumps(e) + "\n" for e in app.log(at)))
                print(app.describe(at) + f"\n  app log: {path}")
    sys.exit(bool(failed))


def expect(what, got, wanted):
    if got != wanted:
        raise AssertionError(f"{what}: expected {wanted}, got {got}")
