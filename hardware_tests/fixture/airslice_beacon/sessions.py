"""Run scripted sessions against a monitor and record them, or against the simulator for comparison.

  python3 -m airslice_beacon.sessions real ADDRESS FOLDER SESSION...      with this host's Bluetooth adapter
  python3 -m airslice_beacon.sessions virtual FOLDER SESSION...|all       this fixture's model, over a virtual link, no radio

Secrets come as JSON on standard input: {"token": 32 hex digits, "wifi": [name, password]}. They, and
the names of nearby networks, are left out of the recordings. One JSONL file is written per session.

Whether the monitor is on Wi-Fi changes what a refused bind does, so choose the order accordingly.
A refused bind off Wi-Fi reopens setup mode: that is how to record setup sessions without a touch-bar
hold. A session that needs normal mode, but finds the monitor in setup mode, first sets it up again with the
same token, and with the network unless the session's name ends in off_wifi. A silent monitor ends the run: it needs a touch-bar hold.
"""
import asyncio, json, logging, os, secrets as random, sys, time
from bumble import hci
from bumble.device import Device, Peer

SERVICE = "22210000"
CHANNELS = {"A": ("00000001", "00000002"), "B": ("0000000D", "0000000E")}
HISTORY = bytes.fromhex("0616CDFD00420000424016F9FF004200004240")
MQTT = b"\x02127.0.0.1,1883,u,p"  # the app's offline placeholder
WRONG = "wrong-password-test"


def step(label, channel, body, wait=3.0, until=("04ff",), secret=False, settle=0.4):
    """body is the frame without its length byte, or a function of the secrets returning it."""
    return dict(label=label, channel=channel, body=body, wait=wait, until=until, secret=secret, settle=settle)


def wifi(s, password=None):
    return b"\x01" + f'"{s["wifi"][0]}","{password or s["wifi"][1]}"'.encode()


def clock(_):
    return b"\x09" + int(time.time()).to_bytes(4, "little")


BIND = step("bind", "A", lambda s: b"\x01" + s["token"], secret=True)
VERIFY = step("verify", "A", lambda s: b"\x02" + s["token"], secret=True)
REFUSED = step("bind_new_token", "A", lambda s: b"\x01" + random.token_bytes(16), secret=True)
JOIN = step("wifi_right", "B", wifi, 30, ("0201",), True)
FAIL = step("wifi_wrong", "B", lambda s: wifi(s, WRONG), 30, ("0201",), True)
MAC = step("mac", "B", b"\x08", until=("0708", "04ff"))
OFFLINE = [step("history_type", "B", HISTORY), step("mqtt", "B", MQTT)]

# name: (mode it needs, steps, how it ends, seconds to listen afterwards)
SESSIONS = {
    "normal_unauthorized": ("normal", [
        MAC, step("scan", "B", b"\x07"), step("mqtt", "B", MQTT), step("unknown_a", "A", b"\x0f"),
        step("unknown_b", "B", b"\x0f"), step("verify_wrong", "A", b"\x02" + bytes(16)),
        step("time_sync", "A", clock)], "disconnect", 20),
    "normal_authorized": ("normal", [
        VERIFY, MAC, step("time_sync", "A", b"\x09\x00\x00\x00\x6a", settle=0),
        step("time_sync_repeat", "A", b"\x09\x00\x00\x00\x6a", settle=4),
        step("time_sync_later", "A", b"\x09\x00\x00\x00\x6a"), step("time_sync_now", "A", clock),
        step("scan", "B", b"\x07", 15, ("never",)), step("history_type", "B", HISTORY)], "disconnect", 20),
    "normal_idle_link": ("normal", [], "hold 60", 15),
    "normal_wifi": ("normal", [VERIFY, JOIN], "disconnect", 30),
    "normal_wifi_mqtt": ("normal", [VERIFY, JOIN, *OFFLINE], "dropped", 30),
    "normal_wrong_wifi_mqtt": ("normal", [VERIFY, FAIL, *OFFLINE], "dropped", 30),
    "normal_mqtt": ("normal", [VERIFY, *OFFLINE], "dropped", 30),
    "normal_refused_bind": ("normal", [REFUSED], "disconnect", 60),           # on Wi-Fi
    "normal_refused_bind_off_wifi": ("normal", [REFUSED], "disconnect", 60),  # after a failed or no join
    # Does ending any connection off Wi-Fi reopen setup mode? The same on Wi-Fi is covered above.
    "normal_wrong_wifi": ("normal", [VERIFY, FAIL], "disconnect", 40),
    "normal_connect_only_off_wifi": ("normal", [], "hold 3", 40),
    "normal_verify_off_wifi": ("normal", [VERIFY, MAC], "disconnect", 40),
    "normal_wrong_token_off_wifi": ("normal", [step("verify_wrong", "A", b"\x02" + bytes(16))], "disconnect", 40),
    "setup_offline": ("setup", [BIND, VERIFY, step("time_sync", "A", clock), MAC, *OFFLINE], "dropped", 30),
    "setup_wifi": ("setup", [BIND, VERIFY, step("time_sync", "A", clock), JOIN, *OFFLINE], "dropped", 30),
    "setup_wrong_wifi": ("setup", [BIND, VERIFY, step("time_sync", "A", clock), FAIL, *OFFLINE], "dropped", 30),
    "setup_abandoned": ("setup", [BIND, VERIFY, step("time_sync", "A", clock), MAC], "disconnect", 40),
    "setup_read_only": ("setup", [MAC], "disconnect", 20),
    # Valid network details, but the network itself switched off. The first needs a monitor that was on
    # Wi-Fi when that happened, and has not been connected to since.
    "normal_network_lost": ("normal", [], "hold 3", 40),
    "normal_network_back": ("normal", [], "hold 3", 40),  # and the network switched on again since
    "normal_network_gone": ("normal", [VERIFY, MAC], "disconnect", 40),
    "normal_network_gone_wifi_mqtt": ("normal", [VERIFY, JOIN, *OFFLINE], "dropped", 30),
    "setup_network_gone": ("setup", [BIND, VERIFY, step("time_sync", "A", clock), JOIN, *OFFLINE], "dropped", 30),
    # The client disappears, as a phone going out of range does. Times count from that moment, so they
    # include the 0.72 s the monitor waits before giving up; the first 1.5 s are not heard.
    "normal_vanish": ("normal", [VERIFY], "vanish", 20),
    "normal_vanish_off_wifi": ("normal", [VERIFY], "vanish", 40),
    "setup_vanish_unbound": ("setup", [MAC], "vanish", 20),
    "setup_vanish_bound": ("setup", [BIND], "vanish", 40),
    "setup_vanish_before_mqtt": ("setup", [BIND, VERIFY, step("time_sync", "A", clock), MAC, OFFLINE[0]], "vanish", 40),
}


def parse(data: bytes):
    """What a packet says: (kind, flags, zero), where zero is "all", "co2" or ""; None if not ours."""
    i = 0
    while i < len(data) and data[i]:
        body = data[i + 2 : i + 1 + data[i]]
        if data[i + 1] == 0x16 and len(body) > 8:
            uuid = int.from_bytes(body[:2], "little")
            if uuid in (0xFDCD, 0xA050):
                v = body[10:]
                co2, rest = any(v[14:16]), any(v[2:6] + v[8:12])
                return "telemetry", f"{body[2]:02x}", "" if co2 else "co2" if rest else "all"
            if uuid in (0xFE95, 0xA095):
                return "mibeacon", body[6], ""
        i += 1 + data[i]
    return None


class Recorder:
    def __init__(self, device, target, own, folder, secrets):
        self.device, self.target, self.own, self.folder, self.secrets = device, target, own, folder, secrets
        self.address = target.to_string(False).upper()
        self.file, self.mode, self.heard_at, self.others, self.scanning = None, None, -1e9, 0, False
        self.connection, self.writers, self.replies = None, {}, asyncio.Queue()
        device.host.on("advertising_report", self._report)

    def add(self, kind, **fields):
        if self.file:
            self.file.write(json.dumps({"t": round(time.monotonic() - self.start, 3), "kind": kind, **fields}) + "\n")
            self.file.flush()

    def _report(self, report):
        if report.address.to_string(False).upper() != self.address:
            self.others += 1
            return
        if not (what := parse(bytes(report.data))):
            return
        kind, value, zero = what
        self.heard_at = time.monotonic()
        self.mode = "normal" if kind == "telemetry" and value == "88" else \
            "off" if kind == "telemetry" and value == "08" else "setup"
        self.add("advert", type=kind, **({"flags": value, "zero": zero} if kind == "telemetry" else {"counter": value}))

    async def listen(self, on=True):
        if on == self.scanning:
            return
        try:
            if on:
                await self.device.start_scanning(legacy=True, active=False, scan_interval=100, scan_window=100,
                                                 own_address_type=self.own, filter_duplicates=False)
            else:
                await self.device.stop_scanning(legacy=True)
            self.scanning = on
        except Exception as error:
            self.add("scan_error", on=on, error=repr(error))

    @property
    def up(self):
        return self.connection is not None and self.connection.handle in self.device.connections

    async def connect(self):
        for attempt in range(1, 7):
            await self.listen(False)
            try:
                self.connection = await self.device.connect(self.target, own_address_type=self.own, timeout=15)
                await asyncio.sleep(0.7)
                if self.up:
                    break
                self.add("failed_to_establish", attempt=attempt)
            except Exception as error:
                self.add("connect_error", attempt=attempt, error=repr(error))
            await self.listen()
            await asyncio.sleep(1.5)
        else:
            raise ConnectionError("could not connect")
        parameters = self.connection.parameters
        self.add("connected", supervision_timeout_ms=getattr(parameters, "supervision_timeout", None))
        self.connection.on("disconnection", lambda reason: self.add("disconnected", reason=int(reason)))
        await self.listen()
        self.writers = {}
        peer = Peer(self.connection)
        await peer.discover_services()
        self.add("services", uuids=[str(s.uuid) for s in peer.services])
        for service in peer.services:
            if SERVICE not in str(service.uuid):
                continue
            for char in await service.discover_characteristics():
                uuid = str(char.uuid).upper()
                for channel, (write, notify) in CHANNELS.items():
                    if uuid.startswith(write) or f"UUID-16:{write[-4:]}" in uuid:
                        self.writers[channel] = char
                    if uuid.startswith(notify) or f"UUID-16:{notify[-4:]}" in uuid:
                        await char.subscribe(lambda value, channel=channel: self._notified(channel, bytes(value)))
        self.add("opened")

    def _notified(self, channel, value):
        text = value.hex()
        if channel == "B" and value[1] in (0x04, 0x07):  # names of nearby networks
            text = value[:4].hex() + "<networks>"
        elif value[:2] == b"\x07\x08":
            text = "0708<address>"
        self.add("notify", channel=channel, data=text)
        self.replies.put_nowait(text)

    async def perform(self, s):
        while not self.replies.empty():
            self.replies.get_nowait()
        if not self.up:
            self.add("skipped", label=s["label"])
            return
        body = s["body"](self.secrets) if callable(s["body"]) else s["body"]
        data = bytes([len(body)]) + body
        self.add("write", label=s["label"], channel=s["channel"], data="<secret>" if s["secret"] else data.hex())
        try:
            for i in range(0, len(data), 20):
                await self.writers[s["channel"]].write_value(data[i : i + 20], with_response=True)
        except Exception as error:
            self.add("write_error", label=s["label"], error=repr(error))
            return
        end = time.monotonic() + s["wait"]
        while self.up and (left := end - time.monotonic()) > 0:
            try:
                if (await asyncio.wait_for(self.replies.get(), min(left, 0.5))).startswith(s["until"]):
                    await asyncio.sleep(s["settle"])
                    return
            except (TimeoutError, asyncio.TimeoutError):
                pass

    async def run(self, name):
        _, steps, ending, after = SESSIONS[name]
        path = os.path.join(self.folder, time.strftime(f"%Y%m%d-%H%M%S-{name}.jsonl"))
        self.start, self.file, others = time.monotonic(), open(path, "w"), self.others
        self.add("session", name=name)
        try:
            await self.listen()
            await asyncio.sleep(4)
            await self.connect()
            for s in steps:
                await self.perform(s)
            wait = {"disconnect": 0, "dropped": 20}.get(ending) or float((ending.split() + [0])[1] if " " in ending else 0)
            end = time.monotonic() + wait
            while self.up and time.monotonic() < end:
                await asyncio.sleep(0.05)
            if self.up and ending == "vanish":
                self.add("vanishing")
                for handle in list(self.device.connections):
                    self.device.on_disconnection(handle, 0x08)
                await self.cut()
                await self.device.power_on()
                self.scanning = False
                self.add("radio_back")
            elif self.up:
                self.add("disconnecting")
                await self.connection.disconnect()
        except Exception as error:
            self.add("error", error=repr(error))
        finally:
            if self.up:
                await self.connection.disconnect()
            await self.listen(False)
            await self.listen()
            await asyncio.sleep(after)
            self.add("end", other_devices_heard=self.others - others)
            self.file.close()
            self.file = None
        return path

    async def ready(self, need, seconds=25):
        """Wait until the monitor is heard; return its mode, once it has been steady for 3 s."""
        await self.listen()
        end, since, last = time.monotonic() + seconds, time.monotonic(), None
        while time.monotonic() < end:
            now = self.mode if time.monotonic() - self.heard_at < 3 else None
            if now != last:
                last, since = now, time.monotonic()
            if now and time.monotonic() - since >= 3:
                return now
            await asyncio.sleep(0.2)
        return None

    async def all(self, names):
        for name in names:
            need = SESSIONS[name][0]
            mode = await self.ready(need)
            if mode == "setup" and need == "normal":
                again = "setup_offline" if name.endswith("off_wifi") else \
                    "setup_network_gone" if "network" in name else "setup_wifi"
                print(f"in setup mode: {again} first", flush=True)
                await self.run(again)
                mode = await self.ready(need)
            if mode != need:
                print(f"STOPPED before {name}: needs {need} mode, monitor is {mode or 'not heard'}", flush=True)
                return False
            path = await self.run(name)
            print(f"{time.strftime('%T')} {name}: {os.path.basename(path)}; now {self.mode}", flush=True)
        return True


async def real(address, folder, names, secrets):
    from bumble.transport import open_transport
    from .radio import cut_power
    name = "hci-socket:0"
    opened = [await open_transport(name)]
    try:
        device = Device.from_config_with_hci(Device().config, opened[0].source, opened[0].sink)
        await device.power_on()
        target = hci.Address(address, hci.Address.PUBLIC_DEVICE_ADDRESS)
        recorder = Recorder(device, target, hci.OwnAddressType.PUBLIC, folder, secrets)

        async def cut():
            opened[0] = await cut_power(name, opened[0], device)
        recorder.cut = cut
        done = await recorder.all(names)
        await recorder.listen(False)
        return done
    finally:
        await opened[0].close()


async def virtual(folder, names, secrets):
    """Each session starts from a fresh simulator already in the mode it needs."""
    from bumble.controller import Controller
    from bumble.host import Host
    from bumble.link import LocalLink
    from bumble.transport.common import AsyncPipeSink
    from .daemon import Beacon
    from .radio import Radio

    class SilentOnReset(Controller):
        lost = None

        def on_hci_reset_command(self, command):
            if self.le_connections and self.lost:
                self.lost()
            self.le_connections = {}
            self.le_legacy_advertiser.stop()  # a real controller stops advertising and scanning too
            self.le_scan_enable = False
            return super().on_hci_reset_command(command)

    async def one(name):
        link, devices, controllers = LocalLink(), [], []
        for address in ("F0:F1:F2:F3:F4:F5", "A0:A1:A2:A3:A4:A5"):
            controller = SilentOnReset(address, link=link, public_address=address)
            device = Device(address=address, host=Host(controller, AsyncPipeSink(controller)))
            await device.power_on()
            devices.append(device)
            controllers.append(controller)
        monitor, central = devices

        def lost():  # the virtual link has no supervision timeout, so act it out
            def end():
                for handle in list(central.connections):
                    central.on_disconnection(handle, 0x08)
            asyncio.get_running_loop().call_later(0.72, end)
        controllers[0].lost = lost

        def vanished():
            handles = [link.handle for link in controllers[0].le_connections.values()]

            def end():
                controllers[0].le_connections = {}
                for handle in handles:
                    controllers[0].send_hci_packet(hci.HCI_Disconnection_Complete_Event(
                        status=0, connection_handle=handle, reason=0x08))
            asyncio.get_running_loop().call_later(0.72, end)
        controllers[1].lost = vanished
        beacon = Beacon(Radio(monitor), "F0:F1:F2:F3:F4:F5", None, logging.getLogger("virtual"))
        send = beacon.radio._send

        async def patched(command):
            if isinstance(command, hci.HCI_LE_Set_Advertising_Parameters_Command):
                command.own_address_type = hci.OwnAddressType.RANDOM
            await send(command)
        beacon.radio._send = patched
        command = beacon.stock._command

        def checked(channel, number, payload):
            beacon.stock.wifi_works = WRONG.encode() not in payload
            return command(channel, number, payload)
        beacon.stock._command = checked
        if SESSIONS[name][0] == "setup":
            beacon.stock.enter_pairing(time.monotonic() - 10)
        else:
            beacon.stock.token, beacon.stock.wifi_connected = secrets["token"], \
                not name.endswith("off_wifi")
        if "network" in name:
            beacon.stock.set_network_gone(True)
            beacon.stock.set_network_gone(name != "normal_network_back")
        stop = asyncio.Event()
        task = asyncio.create_task(beacon.run(stop))
        recorder = Recorder(central, monitor.random_address, hci.OwnAddressType.RANDOM, folder, secrets)
        recorder.cut = central.power_off
        await recorder.run(name)
        stop.set()
        await task
    await asyncio.gather(*(one(name) for name in names))  # separate links, so they can run together
    return True


if __name__ == "__main__":
    kind, *rest = sys.argv[1:]
    given = json.load(sys.stdin)
    given["token"] = bytes.fromhex(given["token"])
    address = [rest.pop(0)] if kind == "real" else []
    folder, *names = rest
    names = list(SESSIONS) if names == ["all"] else names
    if unknown := set(names) - set(SESSIONS):
        sys.exit(f"unknown: {', '.join(unknown)}; choose from {', '.join(SESSIONS)}")
    os.makedirs(folder, exist_ok=True)
    os._exit(0 if asyncio.run({"real": real, "virtual": virtual}[kind](*address, folder, names, given)) else 1)
