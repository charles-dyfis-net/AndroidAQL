"""Setup-mode timer tests on a real monitor. Waits as long as needed for each touch-bar hold.

queue.json lists test names; T1-T3 each start at the next setup-mode entry heard, S starts from
configured mode with no entry needed. Everything heard from the monitor is written to a JSONL file
per test. Other devices are only counted, as proof that the receiver is still hearing.
"""
import asyncio, dataclasses, json, os, secrets, sys, time
from bumble import hci
from bumble.device import Device, Peer
from bumble.transport import open_transport

CHANNELS = {"A": ("00000001", "00000002"), "B": ("0000000D", "0000000E")}
HISTORY = bytes.fromhex("130616CDFD00420000424016F9FF004200004240")
MQTT = b"127.0.0.1,1883,u,p"
FW_HANDLE = 83  # 0x2A26 in setup mode, from the 26 December transcript; checked by value


@dataclasses.dataclass
class Times:  # seconds
    scale: float = 1.0
    t1_min: float = 900
    t2_read: float = 300
    t2_min: float = 1080
    t3_write: float = 180
    t3_min: float = 1020
    tail: float = 300      # silence that ends a test
    longest: float = 2400
    confirm: float = 5     # setup packets must persist this long to count as an entry
    quiet: float = 30      # and follow this much setup silence
    wrong_wifi: float = 20


def frame(command, payload=b""):
    return bytes([len(payload) + 1, command]) + payload


def parse(data: bytes):
    """('t', flags, all_zero) for telemetry, ('m', counter) for MiBeacon, else None."""
    i = 0
    while i < len(data) and data[i]:
        body = data[i + 2 : i + 1 + data[i]]
        if data[i + 1] == 0x16 and len(body) > 8:
            uuid = int.from_bytes(body[:2], "little")
            if uuid in (0xFDCD, 0xA050):
                values = body[2 + 8 :]
                zero = len(values) >= 16 and not any(values[2:6] + values[8:12] + values[14:16])
                return "t", body[2], zero
            if uuid in (0xFE95, 0xA095):
                return "m", body[6]
        i += 1 + data[i]
    return None


class Invalid(Exception):
    pass


class Air:
    """What has been heard, and when (monotonic seconds)."""
    def __init__(self, address):
        self.address, self.log = address.upper(), None
        self.now = time.monotonic
        self.last_pair = self.last_configured = self.last_any = -1e9
        self.last_telemetry = self.last_mibeacon = -1e9
        self.counter = None
        self.burst = None            # (first, last, count, first counter) of the current setup run
        self.others = 0
        self.last_other = self.now()
        self.deaf_max = 0.0
        self.grace_until = -1e9      # our own link explains odd things until then
        self.odd = []                # (kind, time) not explained by our own link
        self.zeros = []
        self.gaps = []
        self.restarts = []           # MiBeacon counter restarts without a pause

    def write(self, **fields):
        if self.log:
            self.log.write(json.dumps({"wall": round(time.time(), 3), "t": round(self.now(), 3), **fields}) + "\n")
            self.log.flush()

    def report(self, report):
        now = self.now()
        if report.address.to_string(False).upper() != self.address:
            self.deaf_max = max(self.deaf_max, now - self.last_other)
            self.others, self.last_other = self.others + 1, now
            return
        self.heard(now, bytes(report.data), report.rssi)

    def heard(self, now, data, rssi=0):
        what = parse(data)
        self.write(e="adv", d=data.hex(), rssi=rssi)
        if not what:
            return
        self.last_any = now
        ours = now < self.grace_until
        if what[0] == "t" and what[2]:
            self.zeros.append((now, what[1]))
            self.write(e="all_zero", flags=what[1])
            if what[1] != 0x88:
                return
        setup = what[0] == "m" or what[1] in (0x0A, 0x8A)
        if what[0] == "t" and what[1] == 0x8A and not ours:
            self.odd.append(("0x8A: something else is connected", now))
        if what[0] == "t" and what[1] == 0x88:
            self.last_configured = now
            if not ours:
                self.odd.append(("0x88: configured by something else", now))
        if not setup:
            return
        if what[0] == "m":
            if self.counter is not None and what[1] < self.counter and self.counter < 250 \
                    and now - self.last_mibeacon < 10:
                self.restarts.append(now)
                self.write(e="counter_restart", before=self.counter, after=what[1])
                if not ours:
                    self.odd.append((f"counter restarted {self.counter}->{what[1]}: new entry", now))
            self.counter, self.last_mibeacon = what[1], now
        else:
            self.last_telemetry = now
        gap = now - self.last_pair
        if 5 < gap < 1e8 and not ours:
            self.gaps.append((round(gap, 1), now))
        if gap > 10 or self.burst is None:
            self.burst = [now, now, 0, self.counter if what[0] == "m" else None]
        self.burst[1], self.burst[2] = now, self.burst[2] + 1
        self.last_pair = now


SCALE = 1.0


class Link:
    """One GATT session that does only what it is told to."""
    def __init__(self, runner):
        self.r, self.air, self.device = runner, runner.air, runner.device
        self.writers, self.replies, self.reason = {}, asyncio.Queue(), None

    async def __aenter__(self):
        self.air.grace_until = 1e18
        for attempt in range(1, 7):
            await self.r.listen(False)
            self.air.write(e="connecting", attempt=attempt)
            try:
                self.connection = await self.device.connect(self.r.target, own_address_type=self.r.own, timeout=15)
                await asyncio.sleep(0.7)
                if self.connection.handle in self.device.connections:
                    break
                self.air.write(e="failed_to_establish")
            except Exception as error:
                self.air.write(e="connect_error", error=repr(error))
            await self.r.listen(True)
            await asyncio.sleep(1.5)
        else:
            self.air.grace_until = self.air.now() + 15
            raise Invalid("could not connect")
        self.air.write(e="connected")
        self.connection.on("disconnection", self._lost)
        self.peer = Peer(self.connection)
        await self.r.listen(True)
        return self

    def _lost(self, reason):
        self.reason, self.ended = int(reason), self.air.now()
        self.air.write(e="disconnected", reason=self.reason)

    @property
    def up(self):
        return self.connection.handle in self.device.connections

    async def __aexit__(self, kind, error, _):
        if self.up:
            self.air.write(e="disconnecting")
            try:
                await self.connection.disconnect()
            except Exception as problem:
                self.air.write(e="disconnect_error", error=repr(problem))
        self.ended = getattr(self, "ended", self.air.now())
        self.air.grace_until = self.air.now() + 20
        await self.r.listen(True)

    async def firmware(self):
        """Read 0x2A26 and nothing else, by its known handle if that is still right."""
        try:
            value = bytes(await self.peer.gatt_client.read_value(FW_HANDLE))
            self.air.write(e="read", handle=FW_HANDLE, value=value.hex())
            if value == b"4.8.5":
                return "by handle"
        except Exception as error:
            self.air.write(e="read_error", error=repr(error))
        from bumble.core import UUID
        for service in await self.peer.discover_service(UUID.from_16_bits(0x180A)):
            for char in await service.discover_characteristics([UUID.from_16_bits(0x2A26)]):
                value = bytes(await char.read_value())
                self.air.write(e="read", discovered=True, value=value.hex())
                return "after discovery"
        raise Invalid("firmware characteristic not read")

    async def open(self, channels="A"):
        """Find the custom service and subscribe to the replies of these channels."""
        for service in await self.peer.discover_services() or self.peer.services:
            if "22210000" not in str(service.uuid):
                continue
            for char in await service.discover_characteristics():
                uuid = str(char.uuid).upper()
                for channel in channels:
                    write, notify = CHANNELS[channel]
                    if uuid.startswith(write) or f"UUID-16:{write[-4:]}" in uuid:
                        self.writers[channel] = char
                    if uuid.startswith(notify) or f"UUID-16:{notify[-4:]}" in uuid:
                        def notified(value, channel=channel):
                            self.air.write(e="notify", ch=channel, d=bytes(value).hex())
                            self.replies.put_nowait(bytes(value).hex())
                        await char.subscribe(notified)
        self.air.write(e="opened", channels=sorted(self.writers))

    async def send(self, label, channel, data, wait=3.0, until=("04ff",), secret=False):
        """Write one frame; return the first reply starting with one of `until`, or None."""
        while not self.replies.empty():
            self.replies.get_nowait()
        if not self.up:
            self.air.write(e="skipped", label=label)
            return "link lost"
        self.air.write(e="write", label=label, ch=channel, d="<redacted>" if secret else data.hex())
        for i in range(0, len(data), 20):
            try:
                await self.writers[channel].write_value(data[i : i + 20], with_response=True)
            except Exception as error:
                self.air.write(e="write_error", label=label, error=repr(error))
                return "write error"
        end = self.air.now() + wait
        while self.up and (left := end - self.air.now()) > 0:
            try:
                reply = await asyncio.wait_for(self.replies.get(), min(left, 0.5))
            except (TimeoutError, asyncio.TimeoutError):
                continue
            if reply.startswith(until):
                return reply
        return None if self.up else "link lost"


class Runner:
    def __init__(self, device, target, own, folder, times=None):
        self.device, self.target, self.own, self.folder = device, target, own, folder
        self.times = times or Times()
        self.air = Air(target.to_string(False))
        device.host.on("advertising_report", self.air.report)
        self.carry = None  # an entry that began during the previous test's tail
        self.on = False

    async def listen(self, on):
        try:
            if on and not self.on:
                await self.device.start_scanning(legacy=True, active=False, scan_interval=100, scan_window=100,
                                                 own_address_type=self.own, filter_duplicates=False)
            elif not on and self.on:
                await self.device.stop_scanning(legacy=True)
            self.on = on
        except Exception as error:
            self.air.write(e="scan_error", on=on, error=repr(error))

    def path(self, name):
        return os.path.join(self.folder, name)

    def queue(self, value=None):
        if value is not None:
            json.dump(value, open(self.path("queue.json"), "w"))
        try:
            return json.load(open(self.path("queue.json")))
        except FileNotFoundError:
            return []

    def status(self, text):
        line = f"{time.strftime('%F %T')} {text}"
        print(line, flush=True)
        open(self.path("status.txt"), "w").write(line + "\n")

    def entered(self):
        """The current run of setup packets, if it has lasted long enough to be a real entry."""
        burst = self.air.burst
        if burst and burst[1] - burst[0] >= self.times.confirm and burst[2] >= 10 \
                and self.air.now() - burst[1] < 5:
            return burst[0], burst[3]
        return None

    async def idle(self):
        said = None
        while True:
            queue, now = self.queue(), self.air.now()
            if not queue:
                say = "IDLE: queue empty"
            elif queue[0] == "S":
                if self.stale and now - self.air.last_pair < self.times.quiet:
                    await asyncio.sleep(0.5)
                    continue
                self.stale = False
                if os.path.exists(self.path("knock")) and now - self.air.last_configured < 5:
                    return "S", None
                if self.carry or self.entered():
                    entry, self.carry = self.carry or self.entered(), None
                    return "S", entry
                say = "READY: hold the touch bar for S" + (
                    "" if os.path.exists(self.path("wifi.txt")) else " (no wifi.txt: the Wi-Fi part would be skipped)")
            else:
                if self.carry:
                    entry, self.carry = self.carry, None
                    return queue[0], entry
                if self.stale and now - self.air.last_pair < self.times.quiet:
                    say = f"WAITING: for the current setup window to end before {queue[0]}"
                else:
                    self.stale = False
                    if entry := self.entered():
                        return queue[0], entry
                    say = f"READY: hold the touch bar for {queue[0]}"
            if say != said:
                self.status(say)
                said = say
            await asyncio.sleep(0.5 * SCALE)

    async def run(self, stop=None):
        await self.listen(True)
        self.stale = True
        await asyncio.sleep(3 * SCALE)
        while not (stop and stop.is_set()):
            name, entry = await self.idle()
            air = self.air
            stamp = time.strftime("%Y%m%d-%H%M%S")
            air.odd, air.zeros, air.gaps, air.restarts, air.deaf_max, air.others = [], [], [], [], 0.0, 0
            air.last_other = air.now()
            with open(self.path(f"{name}-{stamp}.jsonl"), "w") as air.log:
                air.write(e="test", name=name, entry=entry and round(entry[0], 3),
                          first_counter=entry and entry[1])
                self.status(f"RUNNING: {name}")
                try:
                    result = await (self.setup() if name == "S" else self.timed(name, entry[0]))
                    result["valid"] = True
                except Invalid as problem:
                    result = {"valid": False, "problem": str(problem)}
                except Exception as problem:
                    result = {"valid": False, "problem": "runner error " + repr(problem)}
                result.update(name=name, started=stamp, longest_gap_other_devices_s=round(max(air.deaf_max, air.now() - air.last_other), 1),
                              other_packets=air.others, unexplained_gaps=[g[0] for g in air.gaps])
                if entry:
                    result["first_counter"] = entry[1]
                air.write(e="result", **result)
            air.log = None
            with open(self.path("results.jsonl"), "a") as out:
                out.write(json.dumps(result) + "\n")
            queue = self.queue()
            if result["valid"] and name in queue:
                queue.remove(name)
                self.queue(queue)
            self.status(f"DONE: {name} {json.dumps(result)}")
            self.stale = self.carry is None

    async def timed(self, name, entry):
        t, air = self.times, self.air
        least = {"T1": t.t1_min, "T2": t.t2_min, "T3": t.t3_min}[name]
        act_at = {"T1": None, "T2": t.t2_read, "T3": t.t3_write}[name]
        out, link_end = {}, None
        while True:
            await asyncio.sleep(0.25 * SCALE)
            now = air.now()
            if air.odd:
                raise Invalid(air.odd[0][0] + f" at {air.odd[0][1] - entry:.1f} s")
            if act_at is not None and now - entry >= act_at:
                if now - air.last_pair > 5:
                    raise Invalid(f"setup packets had stopped before the session, at {air.last_pair - entry:.1f} s")
                act_at = None
                async with Link(self) as link:
                    if name == "T2":
                        out["read"] = await link.firmware()
                    else:
                        await link.open("A")
                        reply = await link.send("time_sync", "A", frame(9, int(time.time()).to_bytes(4, "little")))
                        out["reply"] = reply
                        if reply != "04ff090000":
                            raise Invalid(f"time sync reply {reply}")
                link_end = link.ended
                out["session_ended_s"] = round(link_end - entry, 1)
                continue
            silent = now - air.last_pair
            since = max(entry + 1, link_end + 15 if link_end else 0)
            if silent < 1 and air.burst[0] > since:
                # Setup packets after a pause of over 10 s. A new entry starts its counter at zero.
                if air.burst[3] not in (0, 1):
                    raise Invalid(f"broadcasts paused, then resumed at {air.burst[0] - entry:.1f} s")
                if fresh := self.entered():
                    self.carry = fresh
                    break
                continue
            if (silent >= t.tail and now - entry >= least) or now - entry >= t.longest:
                out["still_broadcasting"] = silent < 5
                break
        end = self.carry[0] - 1 if self.carry else 1e18
        heard = self.stops(end)
        for key, at in heard.items():
            out[key + "_from_entry_s"] = round(at - entry, 1)
            if link_end:
                out[key + "_from_session_s"] = round(at - link_end, 1)
        out["counter_restarts_from_entry_s"] = [round(at - entry, 1) for at in air.restarts]
        out["all_zero_frames"] = [{"flags": hex(f), "from_entry_s": round(at - entry, 1),
                                   **({"from_session_s": round(at - link_end, 1)} if link_end else {})}
                                  for at, f in air.zeros if entry <= at < end]
        return out

    def stops(self, end):
        """Last telemetry and MiBeacon packets before `end`, read back from the log."""
        self.air.log.flush()
        last = {}
        for line in open(self.air.log.name):
            row = json.loads(line)
            if row["e"] == "adv" and row["t"] < end and (what := parse(bytes.fromhex(row["d"]))):
                if what[0] == "m":
                    last["last_fe95"] = row["t"]
                elif what[1] == 0x0A:
                    last["last_telemetry"] = row["t"]
        return last

    async def until(self, check, seconds):
        end = self.air.now() + seconds
        while self.air.now() < end:
            if check():
                return True
            await asyncio.sleep(0.05)
        return False

    async def mode_after(self, since, seconds):
        """Wait for steady setup or configured broadcasts after `since`; say which, and when."""
        air = self.air
        await self.until(lambda: air.last_telemetry > since + 0.2 and not self.device.connections
                         or air.last_configured > since + 0.2, seconds)
        if air.last_configured > since + 0.2:
            return "0x88", round(air.last_configured - since, 1)
        if air.last_telemetry > since + 0.2:
            return "0x0A", round(air.last_telemetry - since, 1)
        return "silent", None

    async def knock(self, out, key):
        """From configured mode, a bind attempt sends the monitor back to setup mode."""
        async with Link(self) as link:
            await link.open("A")
            out[key + "_reply"] = await link.send("knock", "A", frame(1, secrets.token_bytes(16)))
        start = link.ended
        self.air.grace_until = 1e18
        found = await self.until(lambda: self.air.last_pair > start + 0.5 and self.entered(), 60)
        out[key + "_setup_after_s"] = round(self.entered()[0] - start, 1) if found else None
        if not found:
            raise Invalid(f"{key}: monitor did not enter setup mode; {json.dumps(out)}")

    async def session(self, out, key, token, steps, fresh=True):
        """Bind, verify, set the time, ask for the address, then `steps`. Records each reply."""
        replies = out.setdefault(key, {})
        async with Link(self) as link:
            await link.open("AB")
            if fresh:
                replies["bind"] = await link.send("bind", "A", frame(1, token))
            replies["verify"] = await link.send("verify", "A", frame(2, token))
            if fresh:
                replies["time"] = await link.send("time_sync", "A", frame(9, int(time.time()).to_bytes(4, "little")))
                replies["mac"] = "yes" if (await link.send("mac", "B", frame(8), until=("0708", "04ff")) or "").startswith("0708") else "no"
            for label, data, wait, until, secret in steps:
                replies[label] = await link.send(label, "B", data, wait, until, secret)
            if any(s[0] == "mqtt" for s in steps):
                replies["dropped_link"] = await self.until(lambda: not link.up, 12)
        replies["disconnect_reason"] = link.reason
        mode, after = await self.mode_after(link.ended, 40)
        replies["then"], replies["then_after_s"] = mode, after
        self.air.write(e="then", key=key, mode=mode, after=after)
        return link.ended, mode

    async def setup(self):
        """Tests 5-7. Starts and should end in configured mode."""
        out, air = {}, self.air
        air.grace_until = 1e18
        wifi = None
        if os.path.exists(self.path("wifi.txt")):
            ssid, password = open(self.path("wifi.txt")).read().splitlines()[:2]
            wifi = lambda p: frame(1, f'"{ssid}","{p}"'.encode())
        history = ("history", HISTORY, 3, ("04ff",), False)
        mqtt = ("mqtt", frame(2, MQTT), 5, ("04ff",), False)

        if not self.entered():
            await self.knock(out, "knock1")
        async with Link(self) as link:  # test 7
            await link.open("B")
            out["ota_before_auth"] = await link.send("ota_before_auth", "B", frame(3, b"not-a-url"), 5, ("04ff03", "0203"))
        air.grace_until = 1e18
        await asyncio.sleep(8)

        zeros = len(air.zeros)  # test 6
        ended, mode = await self.session(out, "abandoned", secrets.token_bytes(16), [])
        out["abandoned"]["all_zero"] = [(round(at - ended, 1), hex(f)) for at, f in air.zeros[zeros:]]
        air.grace_until = 1e18
        await asyncio.sleep(5)
        ended, mode = await self.session(out, "retry", secrets.token_bytes(16), [history, mqtt])
        air.grace_until = 1e18
        await asyncio.sleep(15)
        if mode != "0x88" or not wifi:
            out["wifi_test"] = "skipped: " + ("no wifi.txt" if mode == "0x88" else "retry did not reach 0x88")
            return out

        await self.knock(out, "knock2")  # test 5
        air.grace_until = 1e18
        await asyncio.sleep(5)
        token = secrets.token_bytes(16)
        ended, mode = await self.session(out, "wrong_password", token, [
            ("wifi_wrong", wifi("wrong-" + secrets.token_hex(4)), self.times.wrong_wifi, ("0201", "04ff01"), True), history, mqtt])
        air.grace_until = 1e18
        await asyncio.sleep(20)
        if mode == "0x0A":
            await self.session(out, "recovery", secrets.token_bytes(16), [history, mqtt])
        elif mode == "0x88":
            await self.session(out, "right_password", token, [
                ("wifi_right", wifi(password), 30, ("0201", "04ff01"), True)], fresh=False)
        air.grace_until = 1e18
        await asyncio.sleep(10)
        out["final_mode"] = (await self.mode_after(air.now(), 20))[0]
        return out


async def main(address, folder):
    async with await open_transport("hci-socket:0") as transport:
        device = Device.from_config_with_hci(Device().config, transport.source, transport.sink)
        await device.power_on()
        target = hci.Address(address, hci.Address.PUBLIC_DEVICE_ADDRESS)
        await Runner(device, target, hci.OwnAddressType.PUBLIC, folder).run()


if __name__ == "__main__":
    asyncio.run(main(sys.argv[1], sys.argv[2]))
