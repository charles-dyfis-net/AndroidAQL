"""Advertisement encoding. Only test aliases appear here, never real identifiers."""

import dataclasses
import struct

FLAGS = bytes([0x02, 0x01, 0x06])
STOCK_UUID = 0xA050    # stands in for 0xFDCD
ESPHOME_UUID = 0xA051  # stands in for 0xFCD2
MIBEACON_UUID = 0xA095  # stands in for 0xFE95


@dataclasses.dataclass(frozen=True)
class Values:
    co2_ppm: int = 600
    pm25_ugm3: int = 3
    pm10_ugm3: int = 4
    temp_c: float = 22.4
    humidity_pct: float = 43.0
    battery_pct: int = 94


def _service_data(uuid: int, body: bytes) -> bytes:
    data = bytes([len(body) + 3, 0x16]) + struct.pack("<H", uuid) + body
    pdu = FLAGS + data
    if len(pdu) > 31:
        raise ValueError(f"advertisement is {len(pdu)} bytes, limit is 31")
    return pdu


def payload_mac(public_address: str) -> bytes:
    """The address stock embeds in its payload: the radio address minus 2."""
    value = int(public_address.split("/")[0].replace(":", ""), 16)
    return ((value - 2) % (1 << 48)).to_bytes(6, "big")


def mibeacon(counter: int, own: bytes, mac: bytes) -> bytes:
    """The second packet stock sends while pairing: product 0x0C3D, its own address, the payload MAC's tail."""
    body = bytes([0x30, 0x58, 0x3D, 0x0C, counter & 0xFF]) + own[::-1] + bytes([0x1D, mac[5], mac[4]])
    return _service_data(MIBEACON_UUID, body)


def stock(values: Values, mac: bytes, flags: int = 0x88) -> bytes:
    """Stock CGDN1 telemetry (product 0x24). Flags: 0x88 configured, 0x0A pairing, 0x8A being set up."""
    body = bytes([flags, 0x24]) + mac[::-1]
    body += struct.pack("<BBhH", 0x01, 4, round(values.temp_c * 10), round(values.humidity_pct * 10))
    body += struct.pack("<BBHH", 0x12, 4, values.pm25_ugm3, values.pm10_ugm3)
    body += struct.pack("<BBH", 0x13, 2, values.co2_ppm)
    return _service_data(STOCK_UUID, body)


def esphome(values: Values) -> bytes:
    """BTHome v2 as built by esphome-qingping-cgdn1 packages/bthome_true.yaml."""
    body = bytes([0x40, 0x01, values.battery_pct])
    body += struct.pack("<Bh", 0x02, round(values.temp_c * 100))
    body += struct.pack("<BH", 0x03, round(values.humidity_pct * 100))
    body += struct.pack("<BH", 0x0D, values.pm25_ugm3)
    body += struct.pack("<BH", 0x0E, values.pm10_ugm3)
    if values.co2_ppm > 0:
        body += struct.pack("<BH", 0x12, values.co2_ppm)
    return _service_data(ESPHOME_UUID, body)
