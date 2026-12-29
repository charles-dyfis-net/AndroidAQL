"""The firmware download stock performs for Pair B cmd 0x03. Nothing is ever flashed.

Error codes and progress steps as recorded from a real unit (captures/stock-4.8.5-wifi-ota-errors.jsonl
and -ota-success.jsonl).
"""

import asyncio
import ipaddress
import logging
import socket
import struct
import zlib
from urllib.parse import urlsplit

SLOT_SIZE = 0x1E0000
RATE_BYTES_S = 38_000  # measured: 1,853,652 bytes in about 49 s
PROGRESS = [1, *range(5, 100, 5)]
NO_NETWORK, BAD_URL, NO_CONNECTION, NO_LENGTH, BAD_IMAGE, DONE = 0xFF, 0xFE, 0xFC, 0xFB, 0xFA, 0x64


class Failed(Exception):
    def __init__(self, code: int):
        super().__init__(f"upgrade error 0x{code:02x}")
        self.code = code


def crc_ok(image: bytes) -> bool:
    """A little-endian trailer: reflected CRC-32, initial value 0, no final inversion."""
    if len(image) <= 4:
        return False
    return struct.unpack("<I", image[-4:])[0] == ~zlib.crc32(image[:-4], 0xFFFFFFFF) & 0xFFFFFFFF


def is_stock_image(image: bytes) -> bool:
    """The project name in the ESP32 application descriptor."""
    return image[:1] == b"\xe9" and image[80:112].split(b"\0")[0] == b"miio_app"


async def _private_address(host: str, port: int) -> str:
    """The fixture only downloads from the local network."""
    found = await asyncio.get_running_loop().getaddrinfo(host, port, family=socket.AF_INET, type=socket.SOCK_STREAM)
    address = found[0][4][0]
    if not ipaddress.ip_address(address).is_private:
        logging.warning("refusing to download from non-private address %s", address)
        raise Failed(NO_CONNECTION)
    return address


async def download(url: str, progress, rate: float = RATE_BYTES_S) -> bytes:
    """Return the verified image, awaiting progress(percent) on the way; raise Failed otherwise."""
    parts = urlsplit(url)
    try:
        port = parts.port or 80
    except ValueError:
        raise Failed(BAD_URL) from None
    if parts.scheme != "http" or not parts.hostname:
        raise Failed(BAD_URL)
    writer = None
    try:
        async with asyncio.timeout(10):
            address = await _private_address(parts.hostname, port)
            reader, writer = await asyncio.open_connection(address, port)
            path = (parts.path or "/") + ("?" + parts.query if parts.query else "")
            writer.write(f"GET {path} HTTP/1.1\r\nUser-Agent: ESP32 HTTP Client/1.0\r\n"
                         f"Host: {parts.hostname}\r\nContent-Length: 0\r\n\r\n".encode())
            head = await reader.readuntil(b"\r\n\r\n")
        # The status line is ignored: stock downloads a 404 or 301 body and fails on the checksum.
        length = 0
        for line in head.decode("latin-1").split("\r\n")[1:]:
            name, _, value = line.partition(":")
            if name.strip().lower() == "content-length":
                length = int(value.strip())
        if length <= 0:
            raise Failed(NO_LENGTH)
        if length > SLOT_SIZE:
            raise Failed(BAD_IMAGE)
        loop = asyncio.get_running_loop()
        start, image, pending = loop.time(), bytearray(), list(PROGRESS)
        while len(image) < length:
            async with asyncio.timeout(30):
                chunk = await reader.read(min(4096, length - len(image)))
            if not chunk:
                raise Failed(BAD_IMAGE)
            image += chunk
            await asyncio.sleep(max(0, start + len(image) / rate - loop.time()))
            while pending and len(image) * 100 >= pending[0] * length:
                await progress(pending.pop(0))
    except (OSError, asyncio.IncompleteReadError, asyncio.LimitOverrunError, TimeoutError, ValueError):
        raise Failed(NO_CONNECTION) from None
    finally:
        if writer:
            writer.close()
    if not crc_ok(bytes(image)):
        raise Failed(BAD_IMAGE)
    return bytes(image)
