import argparse
import asyncio
import json
import logging
import socket
import sys

from .scenarios import Scenario, parse_replay

SOCKET = "/run/airslice-beacon/control.sock"


def send(socket_path: str, request: dict) -> dict:
    with socket.socket(socket.AF_UNIX) as client:
        client.connect(socket_path)
        client.sendall((json.dumps(request) + "\n").encode())
        with client.makefile() as reply:
            return json.loads(reply.readline())


def main(argv=None):
    parser = argparse.ArgumentParser(prog="airslice-beacon")
    parser.add_argument("--socket", default=SOCKET)
    commands = parser.add_subparsers(dest="command", required=True)
    daemon = commands.add_parser("daemon")
    daemon.add_argument("--transport", default="hci-socket:0")
    daemon.add_argument("--state", default="/var/lib/airslice-beacon/state.json")
    daemon.add_argument("--log", default="/var/log/airslice-beacon/beacon.jsonl")
    daemon.add_argument("--token", default="/var/lib/airslice-beacon/token")
    daemon.add_argument("--port", type=int, default=8737, help="HTTP control API")
    for name in ("status", "start", "stop", "pairing", "configured"):
        commands.add_parser(name)
    commands.add_parser("persona").add_argument("value", choices=["stock", "esphome"])
    commands.add_parser("cadence").add_argument("value", choices=["idle", "burst", "steady"])
    commands.add_parser("wifi", help="whether pairing-mode Wi-Fi setup succeeds").add_argument(
        "value", choices=["ok", "fail"])
    scenario = commands.add_parser("scenario")
    scenario.add_argument("name", choices=[n for n in Scenario.NAMES if n != "replay"])
    scenario.add_argument("--on-s", type=float, default=300)
    scenario.add_argument("--off-s", type=float, default=300)
    replay = commands.add_parser("replay")
    replay.add_argument("file")
    replay.add_argument("--loop", action="store_true")
    scan = commands.add_parser("scan", help="record a monitor's advertisements (stop the daemon first)")
    scan.add_argument("--transport", default="hci-socket:0")
    scan.add_argument("--seconds", type=float, default=300)
    scan.add_argument("--active", action="store_true", help="also request scan responses")
    probe = commands.add_parser("probe", help="provision a monitor and record its behaviour (stop the daemon first)")
    probe.add_argument("address")
    probe.add_argument("--transport", default="hci-socket:0")
    probe.add_argument("--after-s", type=float, default=60)
    probe.add_argument("--plan", help="JSON file of steps to run instead of the provisioning sequence")
    args = parser.parse_args(argv)

    if args.command == "daemon":
        from .daemon import serve

        logging.basicConfig(level=logging.INFO)
        asyncio.run(serve(args.transport, args.socket, args.state, args.log,
                          args.token, args.port))
        return

    if args.command == "scan":
        from .scanner import run

        try:
            asyncio.run(run(args.transport, args.seconds, args.active))
        except OSError as error:
            sys.exit(f"cannot open the Bluetooth controller ({error}); stop airslice-test-beacon and use sudo")
        return

    if args.command == "probe":
        from .probe import run

        asyncio.run(run(args.transport, args.address, args.after_s, args.plan))
        return

    if args.command in ("persona", "cadence", "wifi"):
        request = {"action": args.command, "value": args.value}
    elif args.command == "scenario":
        request = {"action": "scenario", "value": {"name": args.name, "on_s": args.on_s, "off_s": args.off_s}}
    elif args.command == "replay":
        value = {"name": "replay", "rows": parse_replay(args.file), "loop": args.loop}
        request = {"action": "scenario", "value": value}
    else:
        request = {"action": args.command}
    try:
        reply = send(args.socket, request)
    except (FileNotFoundError, ConnectionRefusedError):
        sys.exit("the beacon daemon is not running; see: journalctl -u airslice-test-beacon")
    if not reply["ok"]:
        sys.exit(reply["error"])
    print(json.dumps(reply["status"], indent=2))
