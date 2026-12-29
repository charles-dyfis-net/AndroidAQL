"""Record sessions on the real monitor: python3 record_sessions.py SESSION... (see ../fixture/airslice_beacon/sessions.py)

Uses the token the test app saved, so the app stays paired with the monitor whatever a session does.
Recordings go to ../captures/sessions/, which git ignores. Needs RIG_MONITOR, and the network details
in the file real_monitor.py uses.
"""
import io, json, os, pathlib, subprocess, sys, tarfile, time
import rig, simulator

OUT = pathlib.Path(__file__).parent.parent / "captures/sessions"


def main(names):
    address = rig.setting("RIG_MONITOR")
    if not (token := rig.token(address)):
        sys.exit("the test app has no token for this monitor")
    rig.adb("shell", "am", "force-stop", rig.PACKAGE)
    network = rig.host("cat " + os.environ.get("RIG_WIFI_FILE", rig.REMOTE + "/wifi.txt")).splitlines()[:2]
    simulator.deploy()
    folder = time.strftime("sessions-%Y%m%d-%H%M%S")
    done = subprocess.run([*rig.ssh_command(), f"cd {rig.REMOTE} && sudo sh run_sessions.sh {address} {folder} {' '.join(names)}"],
                          input=json.dumps({"token": token, "wifi": network}), text=True)
    data = subprocess.run([*rig.ssh_command(), f"cd {rig.REMOTE}/{folder} && tar cf - *.jsonl"], capture_output=True).stdout
    OUT.mkdir(parents=True, exist_ok=True)
    with tarfile.open(fileobj=io.BytesIO(data)) as tar:
        tar.extractall(OUT, filter="data")
        text = b"".join(tar.extractfile(m).read() for m in tar.getmembers())
    leaked = [n for n, s in (("token", token), ("password", network[1])) if s.encode() in text or s.encode().hex().encode() in text]
    print("LEAKED: " + ", ".join(leaked) if leaked else f"saved in {OUT}; no secrets in them")
    return done.returncode


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]) if len(sys.argv) > 1 else __doc__)
