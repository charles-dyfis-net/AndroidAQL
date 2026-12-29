"""Start or stop a private simulator on the test host: python3 simulator.py start [ZERO_SECONDS] | stop

It is this checkout's fixture with identifiers only the "sim" test app accepts, because other
AirSlice builds in range would otherwise set up the normal fixture first. The normal fixture is off
while it runs and comes back when it stops, or after four hours. ZERO_SECONDS stretches the all-zero
0x88 packets sent after setup (normally about 2 s).
"""
import io, pathlib, subprocess, sys, tarfile
import rig

HERE = pathlib.Path(__file__).parent


def deploy():
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode="w") as tar:
        for path in sorted((HERE / "host").iterdir()):
            if path.is_file():
                tar.add(path, path.name)
        for path in sorted((HERE.parent / "fixture/airslice_beacon").glob("*.py")):
            tar.add(path, "airslice_beacon/" + path.name)
    subprocess.run([*rig.ssh_command(), f"mkdir -p {rig.REMOTE} && tar xf - -C {rig.REMOTE}"],
                   input=data.getvalue(), check=True, timeout=60)


def start(zero_seconds=None):
    stop()
    deploy()
    rig.host(f"cd {rig.REMOTE} && sudo sh start_private_simulator.sh {float(zero_seconds or 0)}")
    if not rig.wait(lambda: ready(), 20):
        sys.exit("the simulator did not start; see: journalctl -u private-simulator")


def ready():
    try:
        return "mode" in rig.Simulator().status()
    except (RuntimeError, ValueError):
        return False


def stop():
    rig.host("sudo systemctl stop private-simulator 2>/dev/null; true")


if __name__ == "__main__":
    if sys.argv[1:2] == ["start"] and len(sys.argv) <= 3:
        start(*sys.argv[2:])
    elif sys.argv[1:] == ["stop"]:
        stop()
    else:
        sys.exit(__doc__)
    print(rig.host("systemctl is-active private-simulator airslice-test-beacon", check=False).split())
