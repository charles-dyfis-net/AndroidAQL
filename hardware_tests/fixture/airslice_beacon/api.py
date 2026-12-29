"""HTTP control API for integration tests. See integration_test_spec.md.

One request per connection, JSON bodies, bearer token. Runs in the daemon's event loop.
"""

import asyncio
import collections
import hmac
import json
import os
import pathlib
import secrets
import time
from urllib.parse import parse_qs, urlsplit

from . import payloads
from .radio import DEVICE_NAME

API_VERSION = 1
PORT = 8737
MAX_BODY = 1 << 20
MAX_WAIT_S = 60
STATUS_TEXT = {200: "OK", 400: "Bad Request", 401: "Unauthorized", 404: "Not Found"}


class Events:
    """The most recent events, numbered, with long polling."""

    def __init__(self, keep: int = 5000):
        self.items = collections.deque(maxlen=keep)
        self.latest = 0
        self._new = asyncio.Event()

    def add(self, fields: dict):
        self.latest += 1
        self.items.append({"seq": self.latest, **fields})
        self._new.set()
        self._new = asyncio.Event()

    async def after(self, seq: int, wait_s: float) -> dict:
        if seq >= self.latest and wait_s > 0:
            try:
                await asyncio.wait_for(self._new.wait(), wait_s)
            except TimeoutError:
                pass
        oldest = self.items[0]["seq"] if self.items else self.latest + 1
        return {"events": [e for e in self.items if e["seq"] > seq], "oldest": oldest, "latest": self.latest}


def load_token(path: str) -> str:
    """Read the access token, creating it on first boot."""
    try:
        with open(path) as handle:
            if token := handle.read().strip():
                return token
    except FileNotFoundError:
        pass
    token = secrets.token_hex(16)
    with open(path, "w") as handle:
        handle.write(token + "\n")
    os.chmod(path, 0o640)
    return token


def info(beacon) -> dict:
    return {
        "api": API_VERSION,
        "build": str(pathlib.Path(__file__).parent),
        "address": beacon.address,
        "name": DEVICE_NAME,
        "service_uuids": [f"{u:04x}" for u in (payloads.STOCK_UUID, payloads.ESPHOME_UUID, payloads.MIBEACON_UUID)],
    }


async def _route(beacon, method: str, path: str, query: dict, body: dict) -> tuple[int, dict]:
    if method == "GET" and path == "/v1/info":
        return 200, info(beacon)
    if method == "GET" and path == "/v1/status":
        return 200, beacon.status()
    if method == "GET" and path == "/v1/events":
        after = int(query.get("after", ["0"])[0])
        wait_s = min(float(query.get("wait_s", ["0"])[0]), MAX_WAIT_S)
        return 200, await beacon.history.after(after, wait_s)
    if method == "POST" and path == "/v1/reset":
        return 200, await beacon.reset(body)
    if method == "POST" and path == "/v1/command":
        beacon.command(body)
        await beacon.settle()
        return 200, beacon.status()
    if method == "POST" and path == "/v1/faults":
        beacon.set_faults(body)
        return 200, beacon.status()
    return 404, {"error": f"no such request: {method} {path}"}


async def _read_request(reader, token: str):
    head = (await reader.readuntil(b"\r\n\r\n")).decode("latin-1").split("\r\n")
    method, target, _ = head[0].split(" ", 2)
    headers = {}
    for line in head[1:]:
        name, _, value = line.partition(":")
        headers[name.strip().lower()] = value.strip()
    if not hmac.compare_digest(headers.get("authorization", "").encode("latin-1"), f"Bearer {token}".encode()):
        return None
    length = int(headers.get("content-length", "0"))
    if not 0 <= length <= MAX_BODY:
        raise ValueError("body too large")
    body = json.loads(await reader.readexactly(length)) if length else {}
    if not isinstance(body, dict):
        raise ValueError("the body must be a JSON object")
    url = urlsplit(target)
    return method, url.path, parse_qs(url.query), body


async def serve(beacon, token: str, host: str | None = None, port: int = PORT):
    async def client(reader, writer):
        try:
            try:
                async with asyncio.timeout(10):
                    request = await _read_request(reader, token)
                if request is None:
                    status, reply = 401, {"error": "bad or missing token"}
                else:
                    status, reply = await _route(beacon, *request)
            except (ValueError, KeyError, TypeError, TimeoutError, asyncio.IncompleteReadError,
                    asyncio.LimitOverrunError) as error:
                status, reply = 400, {"error": str(error) or type(error).__name__}
            data = json.dumps(reply).encode()
            writer.write(f"HTTP/1.1 {status} {STATUS_TEXT[status]}\r\nContent-Type: application/json\r\n"
                         f"Content-Length: {len(data)}\r\nConnection: close\r\n\r\n".encode() + data)
            await writer.drain()
        except ConnectionError:
            pass
        finally:
            writer.close()

    return await asyncio.start_server(client, host, port)


def now_ms() -> int:
    return time.time_ns() // 1_000_000
