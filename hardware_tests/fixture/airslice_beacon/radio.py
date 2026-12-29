"""Legacy advertising over raw HCI commands, so data and timing are exactly what we set."""

import asyncio
import logging
import os
import random
import time

from bumble import hci
from bumble.transport import open_transport

DEVICE_NAME = "AirSlice TestMonitor"
Parameters = hci.HCI_LE_Set_Advertising_Parameters_Command


def interval_units(ms: float) -> int:
    return round(ms / 0.625)


# (advertising type, minimum interval ms, maximum interval ms)
MODES = {
    # Measured on a configured (0x88) stock unit on USB power: one packet about every 1.02 s.
    ("stock", "idle"): (Parameters.AdvertisingType.ADV_IND, 1022.5, 1022.5),
    ("stock", "burst"): (Parameters.AdvertisingType.ADV_IND, 320, 350),
    # Same mean packet rate as burst: 2.5 packets per 1.35 s.
    ("stock", "steady"): (Parameters.AdvertisingType.ADV_IND, 540, 540),
    ("esphome", "steady"): (Parameters.AdvertisingType.ADV_NONCONN_IND, 320, 400),
}


def scan_response(persona: str) -> bytes:
    """Stock answers scans with its complete local name; ESPHome is not scannable."""
    if persona != "stock":
        return b""
    name = DEVICE_NAME.encode()
    return bytes([len(name) + 1, 0x09]) + name


async def pause(interrupt: asyncio.Event, seconds: float):
    """Sleep, returning early when a command has changed something."""
    try:
        await asyncio.wait_for(interrupt.wait(), seconds)
    except TimeoutError:
        pass


async def cut_power(transport_name: str, transport, device):
    """End every link without a word to the other end, and return the reopened transport.

    A reset is not silent: the test host's controller first sends a terminate packet. Detaching its
    driver cuts its power. About 1.4 s later it has its firmware again and can be opened. The caller
    must then power the device on. Other kinds of transport get a plain reset.
    """
    if not transport_name.startswith("hci-socket:"):
        await device.power_off()
        return transport
    began = time.monotonic()
    adapter = os.path.realpath(f"/sys/class/bluetooth/hci{transport_name.split(':')[1]}/device")
    driver = os.path.realpath(adapter + "/driver")

    def attach(action):
        with open(f"{driver}/{action}", "w") as control:
            control.write(os.path.basename(adapter))
    await transport.close()
    await asyncio.to_thread(attach, "unbind")
    await asyncio.to_thread(attach, "bind")
    while True:
        try:
            transport = await open_transport(transport_name)
            break
        except OSError:  # still loading its firmware
            if time.monotonic() - began > 10:
                raise
            await asyncio.sleep(0.02)
    transport.source.set_packet_sink(device.host)
    device.host.set_packet_sink(transport.sink)
    logging.info("radio cut and reopened in %.2f s", time.monotonic() - began)
    return transport


class Radio:
    def __init__(self, device):
        self.device = device
        self.mode = None
        self.data = None
        self.enabled = False
        # The controller stops advertising by itself when a central connects.
        device.host.on("le_connection", lambda *_: setattr(self, "enabled", False))

    def forget(self):
        """The controller has been reset: everything must be configured again."""
        self.mode, self.data, self.enabled = None, None, False

    async def _send(self, command):
        await self.device.send_sync_command(command)

    async def set_enabled(self, enabled: bool):
        try:
            await self._send(hci.HCI_LE_Set_Advertising_Enable_Command(advertising_enable=int(enabled)))
        except hci.HCI_Error:
            # Disabling an advertiser the controller already stopped is refused.
            if enabled:
                raise
        self.enabled = enabled

    async def configure(self, persona: str, cadence: str, data: bytes):
        """Apply mode and payload. A payload change alone does not interrupt advertising."""
        kind, low, high = MODES[(persona, cadence)]
        await self.advertise(kind, low, high, scan_response(persona), data)

    async def advertise(self, kind, low: float, high: float, response: bytes, data: bytes):
        mode = (kind, low, high, response)
        if mode != self.mode:
            await self.set_enabled(False)
            await self._send(
                Parameters(
                    advertising_interval_min=interval_units(low),
                    advertising_interval_max=interval_units(high),
                    advertising_type=kind,
                    own_address_type=hci.OwnAddressType.PUBLIC,
                    peer_address_type=hci.Address.PUBLIC_DEVICE_ADDRESS,
                    peer_address=hci.Address.ANY,
                    advertising_channel_map=7,
                    advertising_filter_policy=0,
                )
            )
            await self._send(hci.HCI_LE_Set_Scan_Response_Data_Command(scan_response_data=response))
            self.mode = mode
        if data != self.data:
            await self._send(hci.HCI_LE_Set_Advertising_Data_Command(advertising_data=data))
            self.data = data

    async def burst(self, interrupt: asyncio.Event):
        """2 or 3 packets, then quiet, repeating every 1.0 to 1.7 seconds."""
        period = random.uniform(1.0, 1.7)
        window = (random.choice([2, 3]) - 1) * 0.34 + 0.05
        await self.set_enabled(True)
        await pause(interrupt, window)
        await self.set_enabled(False)
        await pause(interrupt, period - window)
