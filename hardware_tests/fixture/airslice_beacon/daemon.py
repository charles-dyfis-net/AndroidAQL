import asyncio
import dataclasses
import json
import logging
import logging.handlers
import os
import re
import signal
import time

from bumble.device import Device, DeviceConfiguration
from bumble.hci import HCI_Error
from bumble.transport import open_transport

from . import api, payloads
from .gatt import Gatt
from .radio import cut_power, DEVICE_NAME, MODES, Parameters, Radio, pause, scan_response
from .scenarios import Scenario
from .stock import Stock

TICK_S = 0.25
SETUP_TICK_S = 0.05


class Beacon:
    def __init__(self, radio: Radio, address: str, state_path: str | None, events: logging.Logger):
        self.radio, self.address, self.state_path, self.events = radio, address, state_path, events
        self.mac = payloads.payload_mac(address)
        self.running, self.persona, self.cadence = True, "stock", "idle"
        self.scenario = Scenario()
        self.values = None
        self._logged = None
        self.changed = asyncio.Event()
        self.applied = asyncio.Event()
        self.stock = Stock(address)
        self.history = api.Events()
        self._mode = None
        self.gatt = Gatt(radio.device, self.stock, self.changed, self._record, self._upgraded)
        self._load()
        self.started = time.monotonic()

    def _load(self):
        if not self.state_path or not os.path.exists(self.state_path):
            return
        try:
            with open(self.state_path) as handle:
                state = json.load(handle)
            self.scenario = Scenario(**state["scenario"])
            self.running, self.persona, self.cadence = state["running"], state["persona"], state["cadence"]
            self.stock.wifi_connected = state.get("wifi_connected", False)
            if state.get("token"):
                self.stock.token = bytes.fromhex(state["token"])
        except (OSError, ValueError, KeyError, TypeError) as error:
            logging.warning("ignoring unreadable state file: %s", error)

    def _save(self):
        if not self.state_path:
            return
        temporary = self.state_path + ".new"
        with open(temporary, "w") as handle:
            json.dump(
                {"running": self.running, "persona": self.persona, "cadence": self.cadence,
                 "scenario": self.scenario.to_dict(), "token": self.stock.token and self.stock.token.hex(),
                 "wifi_connected": self.stock.wifi_connected},
                handle,
            )
        os.replace(temporary, self.state_path)

    def command(self, request: dict) -> dict:
        action = request.get("action")
        if action in ("start", "stop"):
            self.running = action == "start"
            if self.running:
                self.started = time.monotonic()
        elif action == "persona" and request.get("value") in ("stock", "esphome"):
            self.persona = request["value"]
        elif action == "cadence" and request.get("value") in ("idle", "burst", "steady"):
            self.cadence = request["value"]
        elif action == "scenario":
            self.scenario = Scenario(**request["value"])
            self.started = time.monotonic()
        elif action == "pairing":
            self.persona = "stock"
            self.stock.enter_pairing(time.monotonic())
        elif action == "configured":
            self.persona = "stock"
            self.stock.enter_configured()
        elif action == "wifi" and request.get("value") in ("ok", "fail"):
            self.stock.wifi_works = request["value"] == "ok"
        elif action != "status":
            raise ValueError(f"bad request: {request}")
        if action != "status":
            self._save()
            self.applied.clear()
            self.changed.set()
        return self.status()

    async def settle(self):
        """Wait until the radio reflects the last change."""
        await asyncio.wait_for(self.applied.wait(), 5)

    async def reset(self, request: dict) -> dict:
        """Return to a known state for a test. Everything is validated before anything changes."""
        unknown = set(request) - {"mode", "values", "token", "wifi_connected"}
        mode, values = request.get("mode"), request.get("values")
        if unknown or mode not in ("configured", "pairing"):
            raise ValueError("reset needs mode configured or pairing; also values, token, wifi_connected")
        token, wifi = request.get("token"), request.get("wifi_connected", False)
        if mode == "pairing" and (token is not None or wifi):
            raise ValueError("token and wifi_connected apply only to configured mode")
        if token is not None and (not isinstance(token, str) or len(bytes.fromhex(token)) != 16):
            raise ValueError("token must be 32 hex characters")
        if not isinstance(wifi, bool):
            raise ValueError("wifi_connected must be true or false")
        scenario = Scenario() if values is None else Scenario("replay", rows=[values], loop=True)

        if self.gatt.upgrade_task:
            self.gatt.upgrade_task.cancel()
        self.gatt.go_silent("reset")
        self.gatt.drop_after = None
        self.stock.reset()
        self.running, self.persona, self.cadence = True, "stock", "idle"
        self.scenario, self.started = scenario, time.monotonic()
        if mode == "pairing":
            self.stock.enter_pairing(time.monotonic())
        else:
            self.stock.token = None if token is None else bytes.fromhex(token)
            self.stock.wifi_connected = wifi
        self._save()
        self.applied.clear()
        self.changed.set()
        await self.settle()
        return {**self.status(), "latest": self.history.latest}

    def set_faults(self, request: dict):
        """Arm or clear failures; keys left out are unchanged."""
        if unknown := set(request) - {"wifi_fail", "network_gone", "auth_reject", "drop_after"}:
            raise ValueError(f"unknown fault: {', '.join(sorted(unknown))}")
        for key in ("wifi_fail", "network_gone", "auth_reject"):
            if not isinstance(request.get(key, False), bool):
                raise ValueError(f"{key} must be true or false")
        drop = request.get("drop_after")
        if drop is not None and not (isinstance(drop, str) and re.fullmatch("[ab]:[0-9a-f]{2}", drop)):
            raise ValueError("drop_after is a channel and a hex command, such as b:08")
        if "wifi_fail" in request:
            self.stock.wifi_works = not request["wifi_fail"]
        if "network_gone" in request:
            self.stock.set_network_gone(request["network_gone"])
        if "auth_reject" in request:
            self.stock.auth_reject = request["auth_reject"]
        if "drop_after" in request:
            self.gatt.drop_after = drop and (drop[0].upper(), int(drop[2:], 16))

    def status(self) -> dict:
        drop = self.gatt.drop_after
        return {
            "faults": {"wifi_fail": not self.stock.wifi_works, "network_gone": self.stock.network_gone,
                       "auth_reject": self.stock.auth_reject,
                       "drop_after": drop and f"{drop[0].lower()}:{drop[1]:02x}"},
            "running": self.running,
            "advertising": self.values is not None,
            "persona": self.persona,
            "cadence": self.cadence if self.persona == "stock" else "steady",
            "scenario": self.scenario.name,
            "address": self.address,
            "mode": self.stock.mode,
            "connected": self.stock.connected,
            "wifi": self.stock.wifi_connected,
            "values": dataclasses.asdict(self.values) if self.values else None,
            "pdu_hex": self.radio.data.hex() if self.values and self.radio.data else None,
        }

    def _record(self, **fields):
        fields = {"ts_ms": api.now_ms(), **fields}
        self.history.add(fields)
        self.events.info(json.dumps(fields))
        if fields.get("event") == "disconnected":
            self._save()

    def _upgraded(self, stock_image: bool):
        # Anything but the stock application is taken to be the ESPHome build.
        if not stock_image:
            self.persona = "esphome"
        self._save()

    async def _step_stock(self):
        """Advertise whatever the stock model says, outside the plain configured case."""
        wanted = self.stock.broadcast(time.monotonic(), self.values, MODES[("stock", "idle")][1])
        if wanted is None:
            self.values = None
            if self.radio.enabled:
                await self.radio.set_enabled(False)
        else:
            kind = MODES[("stock", "idle")][0]
            response = scan_response("stock")
            try:
                await self.radio.advertise(kind, wanted.interval_ms, wanted.interval_ms, response, wanted.data)
                if not self.radio.enabled:
                    await self.radio.set_enabled(True)
            except HCI_Error as error:
                # Some controllers refuse connectable advertising while connected.
                if not self.stock.connected:
                    raise
                scannable = Parameters.AdvertisingType.ADV_SCAN_IND
                try:
                    await self.radio.advertise(scannable, max(100, wanted.interval_ms),
                                               max(100, wanted.interval_ms), response, wanted.data)
                    await self.radio.set_enabled(True)
                except HCI_Error:
                    logging.warning("cannot advertise while connected: %s", error)
        self._report()
        await pause(self.changed, SETUP_TICK_S)

    def _log(self):
        status = self.status()
        key = (status["advertising"], status["persona"], status["pdu_hex"])
        if key != self._logged:
            self._logged = key
            self.events.info(json.dumps({"ts_ms": api.now_ms(), **status}))
        if (mode := (status["mode"], status["persona"])) != self._mode:
            self._mode = mode
            self.history.add({"ts_ms": api.now_ms(), "event": "mode", "mode": mode[0], "persona": mode[1]})

    def _report(self):
        """Call once the radio matches the current settings."""
        self._log()
        if not self.changed.is_set():
            self.applied.set()

    async def cut_radio(self):
        """End the link without telling the other end. Enough on a virtual link; see serve()."""
        await self.radio.device.power_off()

    async def step(self):
        self.changed.clear()
        if self.gatt.link_lost:
            self.gatt.link_lost = False
            # No event will follow, so tell Bumble first, or it keeps the old subscriptions and
            # sends later replies twice.
            for handle in list(self.radio.device.connections):
                self.radio.device.on_disconnection(handle, 0x08)
            await self.cut_radio()
            await self.radio.device.power_on()
            self.radio.forget()
        self.values = self.scenario.at(time.monotonic() - self.started) if self.running else None
        stock = self.stock
        plain = (stock.mode == "configured" and not stock.connected
                 and time.monotonic() >= max(stock.warm_until, stock.zero_until, stock.quiet_until))
        if self.values is not None and self.persona == "stock" and not plain:
            await self._step_stock()
            return
        if self.values is None:
            if self.radio.enabled:
                await self.radio.set_enabled(False)
            self._report()
            await pause(self.changed, TICK_S)
            return
        persona = self.persona
        cadence = self.cadence if persona == "stock" else "steady"
        data = payloads.stock(self.values, self.mac) if persona == "stock" else payloads.esphome(self.values)
        await self.radio.configure(persona, cadence, data)
        if persona == "stock" and cadence == "burst":
            self._report()
            await self.radio.burst(self.changed)
        else:
            if not self.radio.enabled:
                await self.radio.set_enabled(True)
            self._report()
            await pause(self.changed, TICK_S)

    async def run(self, stop: asyncio.Event):
        try:
            while not stop.is_set():
                await self.step()
        finally:
            await self.radio.set_enabled(False)

    async def serve_client(self, reader, writer):
        try:
            request = json.loads(await reader.readline())
            status = self.command(request)
            if request.get("action") != "status":
                await asyncio.wait_for(self.applied.wait(), 5)
                status = self.status()
            reply = {"ok": True, "status": status}
        except Exception as error:  # report any bad request to the client
            reply = {"ok": False, "error": str(error)}
        writer.write((json.dumps(reply) + "\n").encode())
        await writer.drain()
        writer.close()


async def open_device(transport_name: str):
    transport = await open_transport(transport_name)
    config = DeviceConfiguration(name=DEVICE_NAME)
    device = Device.from_config_with_hci(config, transport.source, transport.sink)
    await device.power_on()
    return transport, device


async def serve(transport_name: str, socket_path: str, state_path: str, log_path: str,
                token_path: str, port: int):
    events = logging.getLogger("events")
    events.propagate = False
    events.setLevel(logging.INFO)
    events.addHandler(logging.handlers.RotatingFileHandler(log_path, maxBytes=1 << 30, backupCount=10))

    transport, device = await open_device(transport_name)
    opened = [transport]

    async def cut_radio():
        opened[0] = await cut_power(transport_name, opened[0], device)

    try:
        address = str(device.public_address).split("/")[0]
        beacon = Beacon(Radio(device), address, state_path, events)
        beacon.cut_radio = cut_radio
        stop = asyncio.Event()
        for number in (signal.SIGINT, signal.SIGTERM):
            asyncio.get_running_loop().add_signal_handler(number, stop.set)
        if os.path.exists(socket_path):
            os.unlink(socket_path)
        server = await asyncio.start_unix_server(beacon.serve_client, socket_path, limit=16 << 20)
        os.chmod(socket_path, 0o660)
        async with server, await api.serve(beacon, api.load_token(token_path), port=port):
            logging.info("advertising as %s", address)
            await beacon.run(stop)
    finally:
        await opened[0].close()
