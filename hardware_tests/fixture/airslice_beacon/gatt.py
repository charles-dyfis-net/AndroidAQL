"""GATT server matching the table read from a real unit, wired to the Stock model."""

import asyncio
import hashlib
import logging
import time

from bumble.gatt import Characteristic, CharacteristicValue, Service

from . import upgrade
from .stock import DROP_AFTER_MQTT_S, RESTART_AFTER_DROP_S

SUFFIX = "-554a-4546-5542-46534450464d"
CHANNELS = {"A": ("00000001", "00000002"), "B": ("0000000d", "0000000e"), "C": ("00000017", "00000018")}
SERIAL = "TEST000000000001"
Properties = Characteristic.Properties


def _read(uuid: str, value: bytes):
    return Characteristic(uuid, Properties.READ, Characteristic.READABLE, value)


class Gatt:
    def __init__(self, device, stock, changed: asyncio.Event, record=lambda **fields: None,
                 upgraded=lambda stock_image: None):
        self.device, self.stock, self.changed, self.record = device, stock, changed, record
        self.upgraded = upgraded
        self.rate = upgrade.RATE_BYTES_S
        self.upgrade_task = None
        self.drop_after = None   # fault: (channel, command) on which to fall silent, once
        self.link_lost = False   # the daemon must reset the controller
        stock.on_frame = self._frame
        self.handle = None
        self.notify = {}
        self._tasks = set()
        self._queue = asyncio.Queue()
        custom = []
        for channel, (write, notify) in CHANNELS.items():
            out = Characteristic(notify + SUFFIX, Properties.NOTIFY, Characteristic.READABLE)
            self.notify[channel] = out
            value = CharacteristicValue(write=lambda _, data, channel=channel: self._write(channel, bytes(data)))
            custom += [
                Characteristic(write + SUFFIX, Properties.WRITE | Properties.WRITE_WITHOUT_RESPONSE,
                               Characteristic.WRITEABLE, value),
                out,
            ]
        information = [
            _read("2A29", b"Qingping Technology (Beijing) Co., Ltd."),
            _read("2A24", b"CGDN1"),
            _read("2A25", SERIAL.encode()),
            _read("2A27", b"0001"),
            _read("2A26", b"4.8.5"),
        ]
        device.add_service(Service("22210000" + SUFFIX, custom))
        device.add_service(Service("180A", information))
        # Host events: Device's own connection event needs extended advertising commands.
        device.host.on("le_connection", self._connected)
        device.host.on("disconnection", self._disconnected)

    def _spawn(self, coroutine):
        task = asyncio.get_running_loop().create_task(coroutine)
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)
        return task

    def _connected(self, handle, *_):
        self.handle = handle
        self.stock.connect()
        self.record(event="connected")
        self._queue = asyncio.Queue()
        self._spawn(self._send(handle, self._queue))
        self.changed.set()

    def _disconnected(self, handle, reason):
        if handle != self.handle:
            return
        self.handle = None
        self._queue.put_nowait(None)
        self.stock.disconnect(time.monotonic())
        self.record(event="disconnected", reason=reason)
        self.changed.set()

    def go_silent(self, cause: str, restart_after: float = 0.0):
        """Drop the link without telling the other end, as a restarting unit does.

        Only a controller reset does that, and the daemon performs it between its own commands.
        """
        if self.handle is None:
            return
        self.handle = None
        self.link_lost = True
        self._queue.put_nowait(None)
        self.stock.disconnect(time.monotonic() + restart_after)
        self.record(event="disconnected", reason="silent", cause=cause)
        self.changed.set()

    def _frame(self, channel: str, command: int, payload: bytes) -> bool:
        """Record a complete frame, without secrets; apply the drop_after fault."""
        fields = {"event": "frame", "channel": channel, "command": command, "length": len(payload)}
        text = payload.decode("utf-8", "replace")
        if channel == "B" and command == 0x01 and text.startswith('"'):
            fields["ssid"] = text[1:].split('","')[0]
        elif channel == "B" and command == 0x02 and len(parts := text.split(",")) >= 4:
            fields["mqtt_host"], fields["mqtt_port"] = parts[0], parts[1]
        elif channel == "B" and command == 0x03:
            fields["url"] = text
        self.record(**fields)
        if self.drop_after == (channel, command):
            self.drop_after = None
            self.go_silent("drop_after")
            return True
        return False

    def _write(self, channel: str, data: bytes):
        if self.handle is None:
            return
        # Frames are not logged: they can hold a Wi-Fi password or a token.
        self.record(event="write", channel=channel, length=len(data))
        if channel == "C" or not data:
            return
        provisioned = self.stock.provisioned
        now = time.monotonic()
        for delay, reply_channel, reply in self.stock.write(channel, data, now):
            self._queue.put_nowait((now + delay, reply_channel, reply))
        if (url := self.stock.upgrade_url) is not None:
            self.stock.upgrade_url = None
            if self.upgrade_task is None or self.upgrade_task.done():
                self.upgrade_task = self._spawn(self._upgrade(url))
        if self.stock.provisioned and not provisioned:
            self._spawn(self._drop(self.handle))
        self.changed.set()

    async def _send(self, handle, queue):
        """Send replies one at a time, in order, each no earlier than its time."""
        while (item := await queue.get()) is not None and handle == self.handle:
            due, channel, reply = item
            await asyncio.sleep(max(0, due - time.monotonic()))
            if handle != self.handle:
                return
            self.record(event="notify", channel=channel, data=reply.hex())
            await self.device.notify_subscribers(self.notify[channel], reply)

    async def _status(self, value: int):
        """An upgrade progress or result notification, if anyone is still there to hear it."""
        if self.handle is not None:
            reply = bytes([0x02, 0x03, value])
            self.record(event="notify", channel="B", data=reply.hex())
            await self.device.notify_subscribers(self.notify["B"], reply)

    async def _upgrade(self, url: str):
        self.record(event="upgrade", url=url)
        if url.startswith("https://"):
            # Stock crashes and reboots without a reply (AndroidAQL notes, not re-recorded).
            await asyncio.sleep(2.2)
        else:
            try:
                image = await upgrade.download(url, self._status, self.rate)
            except upgrade.Failed as failure:
                await asyncio.sleep(0.1)
                self.record(event="upgrade_result", code=failure.code)
                await self._status(failure.code)
                return
            await asyncio.sleep(min(3.0, 3.0 * upgrade.RATE_BYTES_S / self.rate))
            await self._status(upgrade.DONE)
            await asyncio.sleep(1.0)
            await self._status(upgrade.DONE)
            await asyncio.sleep(1.0)
            stock_image = upgrade.is_stock_image(image)
            self.record(event="upgrade_result", code=upgrade.DONE, bytes=len(image),
                        sha256=hashlib.sha256(image).hexdigest(), stock=stock_image)
            self.upgraded(stock_image)
        self.go_silent("reboot after upgrade")
        self.stock.reboot(time.monotonic())
        self.changed.set()

    async def _drop(self, handle):
        await asyncio.sleep(DROP_AFTER_MQTT_S)
        if handle == self.handle:
            self.go_silent("restart after MQTT", RESTART_AFTER_DROP_S)
