"""Act as the app against a monitor and record what it does: GATT table, replies, advertising.

This provisions the monitor: it binds a token and sets its MQTT server to a local placeholder.
It never sends Wi-Fi credentials or a firmware update.
"""

import asyncio
import json
import time

from bumble import hci
from bumble.device import Device, Peer
from bumble.gatt import Characteristic
from bumble.transport import open_transport

from .scanner import Recorder

SERVICE_PREFIX = "22210000"
CHANNELS = {"A": ("00000001", "00000002"), "B": ("0000000D", "0000000E")}
TOKEN = bytes(range(0xA0, 0xB0))
MQTT = "127.0.0.1,1883,u,p"
HISTORY_TYPE = bytes.fromhex("130616CDFD00420000424016F9FF004200004240")


def frame(command: int, payload: bytes = b"") -> bytes:
    return bytes([len(payload) + 1, command]) + payload


def steps():
    """(label, channel, frame, seconds to wait for replies)"""
    epoch = int(time.time()).to_bytes(4, "little")
    return [
        ("mac_before_auth", "B", frame(0x08), 2),
        ("unknown_command", "A", frame(0x0F), 2),
        ("verify_before_bind", "A", frame(0x02, TOKEN), 2),
        ("bind", "A", frame(0x01, TOKEN), 3),
        ("verify_wrong_token", "A", frame(0x02, bytes(16)), 3),
        ("verify", "A", frame(0x02, TOKEN), 3),
        ("time_sync", "A", frame(0x09, epoch), 2),
        ("mac", "B", frame(0x08), 2),
        ("wifi_scan", "B", frame(0x07), 12),
        ("history_type", "B", HISTORY_TYPE, 3),
        ("mqtt", "B", frame(0x02, MQTT.encode()), 12),
    ]


class Transcript:
    def __init__(self, emit):
        self.emit = emit
        self.start = time.monotonic()

    def add(self, kind, **fields):
        self.emit(json.dumps({"t": round(time.monotonic() - self.start, 3), "kind": kind, **fields}))


def load_plan(path: str):
    """A JSON list of steps: label, channel, command, payload text, wait, and optionally until, secret.

    "until" lists reply prefixes (hex) that end the wait early. "secret" keeps the payload
    (for example a Wi-Fi password) out of the recording.
    """
    with open(path) as handle:
        return [
            (step["label"], step["channel"], frame(step["command"], bytes.fromhex(step["hex"]) if "hex" in step else step.get("text", "").encode()), step["wait"],
             tuple(step.get("until", ())), step.get("secret", False))
            for step in json.load(handle)
        ]


async def record(peer: Peer, log: Transcript, plan, replies: asyncio.Queue):
    await peer.discover_services()
    writers = {}
    for service in peer.services:
        await service.discover_characteristics()
        for char in service.characteristics:
            entry = {"service": str(service.uuid), "uuid": str(char.uuid), "properties": str(char.properties),
                     "handle": char.handle}
            if char.properties & Characteristic.Properties.READ:
                try:
                    value = bytes(await char.read_value())
                    # The serial number identifies the unit.
                    entry["value"] = "<redacted>" if "2A25" in str(char.uuid).upper() else value.hex()
                except Exception as error:
                    entry["read_error"] = str(error)
            log.add("characteristic", **entry)
            if SERVICE_PREFIX in str(service.uuid):
                for channel, (write, notify) in CHANNELS.items():
                    uuid = str(char.uuid).upper()
                    if uuid.startswith(write) or f"UUID-16:{write[-4:]}" in uuid:
                        writers[channel] = char
                    if uuid.startswith(notify) or f"UUID-16:{notify[-4:]}" in uuid:
                        def notified(value, channel=channel):
                            log.add("notify", channel=channel, data=bytes(value).hex())
                            replies.put_nowait(bytes(value).hex())

                        await char.subscribe(notified)
    for label, channel, data, wait, *options in plan:
        until, secret = options if options else ((), False)
        if peer.connection.handle not in peer.connection.device.connections:
            log.add("skipped", label=label)
            continue
        while not replies.empty():
            replies.get_nowait()
        log.add("write", label=label, channel=channel, data="<redacted>" if secret else data.hex())
        for offset in range(0, len(data), 20):
            try:
                await writers[channel].write_value(data[offset : offset + 20], with_response=True)
            except Exception as error:
                log.add("write_error", label=label, error=str(error))
        await wait_for_reply(peer, replies, until, wait)


async def wait_for_reply(peer: Peer, replies: asyncio.Queue, until, seconds: float):
    """Wait the full time, or until a wanted reply or the loss of the link."""
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline and peer.connection.handle in peer.connection.device.connections:
        try:
            reply = await asyncio.wait_for(replies.get(), min(1.0, max(0.01, deadline - time.monotonic())))
        except TimeoutError:
            continue
        if until and reply.startswith(until):
            await asyncio.sleep(1)  # catch repeats of the final reply
            return


async def probe(device: Device, address: hci.Address, log: Transcript, plan, after_s: float,
                own=hci.OwnAddressType.PUBLIC):
    advertising = Recorder(lambda line: log.add("advert", line=line.split(" ", 1)[1]))
    device.host.on("advertising_report", advertising)

    async def listen():
        await device.start_scanning(legacy=True, active=False, scan_interval=100, scan_window=100,
                                    own_address_type=own, filter_duplicates=False)

    # The first attempt often fails to establish; the app retries the same way.
    for attempt in range(1, 6):
        log.add("connecting", address=str(address), attempt=attempt)
        connection = await device.connect(address, own_address_type=own, timeout=20)
        await asyncio.sleep(1.0)
        if connection.handle in device.connections:
            break
        log.add("failed_to_establish")
        await asyncio.sleep(1.5)
    else:
        raise ConnectionError("could not keep a connection")
    log.add("connected")
    connection.on("disconnection", lambda reason: log.add("disconnected", reason=reason))
    try:
        await listen()
    except Exception as error:
        log.add("scan_error", error=str(error))
    try:
        await record(Peer(connection), log, plan, asyncio.Queue())
    finally:
        if connection.handle in device.connections:
            await connection.disconnect()
        if not device.is_scanning:
            await listen()
        await asyncio.sleep(after_s)
        await device.stop_scanning(legacy=True)


async def run(transport_name: str, address: str, after_s: float, plan_path: str | None = None):
    async with await open_transport(transport_name) as transport:
        device = Device.from_config_with_hci(Device().config, transport.source, transport.sink)
        await device.power_on()
        public = hci.Address(address, hci.Address.PUBLIC_DEVICE_ADDRESS)
        await probe(device, public, Transcript(lambda line: print(line, flush=True)),
                    load_plan(plan_path) if plan_path else steps(), after_s)
