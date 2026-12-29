"""Record advertisements from one monitor, to measure what it really transmits.

Uses the Bluetooth controller exclusively, so the beacon daemon must be stopped.
"""

import asyncio
import sys
import time

from bumble import hci
from bumble.device import Device
from bumble.transport import open_transport

SERVICE_UUIDS = (0xFDCD, 0xFE95, 0xA050, 0xA051, 0xA095)
NAMES = (b"Qingping Air Monitor Lite", b"AirSlice TestMonitor")
EVENTS = {0: "ADV_IND", 1: "ADV_DIRECT_IND", 2: "ADV_SCAN_IND", 3: "ADV_NONCONN_IND", 4: "SCAN_RSP"}


def is_monitor(data: bytes) -> bool:
    offset = 0
    while offset < len(data) and data[offset]:
        kind, value = data[offset + 1 : offset + 2], data[offset + 2 : offset + 1 + data[offset]]
        if kind == b"\x16" and int.from_bytes(value[:2], "little") in SERVICE_UUIDS:
            return True
        if kind in (b"\x08", b"\x09") and value in NAMES:
            return True
        offset += 1 + data[offset]
    return False


class Recorder:
    """Keeps every report from any address that has sent monitor data."""

    def __init__(self, emit=lambda line: None):
        self.emit = emit
        self.records = []
        self.addresses = set()

    def __call__(self, report):
        address = report.address.to_string(False)
        data = bytes(report.data)
        if is_monitor(data):
            self.addresses.add(address)
        elif address not in self.addresses:
            return
        event = EVENTS.get(int(report.event_type), str(int(report.event_type)))
        record = (time.monotonic(), event, address, report.rssi, data.hex())
        self.records.append(record)
        self.emit(f"{time.time():.3f} {event} {address} {record[3]} {record[4]}")

    def summary(self) -> str:
        lines = []
        for key in sorted({(r[2], r[1]) for r in self.records}):
            times = [r[0] for r in self.records if (r[2], r[1]) == key]
            gaps = sorted(b - a for a, b in zip(times, times[1:]))
            text = f"{key[0]} {key[1]}: {len(times)} reports"
            if gaps:
                at = lambda q: gaps[min(len(gaps) - 1, int(q * len(gaps)))]
                text += f", gap s p10 {at(0.1):.3f} p50 {at(0.5):.3f} p90 {at(0.9):.3f} max {gaps[-1]:.3f}"
            lines.append(text)
        return "\n".join(lines) or "no monitor heard"


async def scan(device: Device, seconds: float, active: bool, recorder: Recorder):
    device.host.on("advertising_report", recorder)
    # Window equal to interval: listen continuously.
    await device.start_scanning(
        legacy=True,
        active=active,
        scan_interval=100,
        scan_window=100,
        own_address_type=hci.OwnAddressType.PUBLIC,
        filter_duplicates=False,
    )
    try:
        await asyncio.sleep(seconds)
    finally:
        await device.stop_scanning(legacy=True)


async def run(transport_name: str, seconds: float, active: bool):
    async with await open_transport(transport_name) as transport:
        device = Device.from_config_with_hci(Device().config, transport.source, transport.sink)
        await device.power_on()
        recorder = Recorder(lambda line: print(line, flush=True))
        await scan(device, seconds, active, recorder)
        print(recorder.summary(), file=sys.stderr)
