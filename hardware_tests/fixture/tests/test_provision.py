"""The daemon's GATT server, driven over a virtual link by the same recorder used on the real unit."""

import asyncio
import json
import logging
import struct
import unittest
import zlib

from bumble import hci
from bumble.controller import Controller
from bumble.device import Device
from bumble.host import Host
from bumble.link import LocalLink
from bumble.transport.common import AsyncPipeSink

from airslice_beacon import api, probe
from airslice_beacon.daemon import Beacon
from airslice_beacon.radio import Radio


class SilentOnReset(Controller):
    """The stock virtual controller ignores HCI Reset; a real one forgets its links, silently."""

    def on_hci_reset_command(self, command):
        self.le_connections = {}
        return super().on_hci_reset_command(command)


class OverTheAir(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        link = LocalLink()
        devices = []
        for address in ("F0:F1:F2:F3:F4:F5", "A0:A1:A2:A3:A4:A5"):
            controller = SilentOnReset(address, link=link, public_address=address)
            device = Device(address=address, host=Host(controller, AsyncPipeSink(controller)))
            await device.power_on()
            devices.append(device)
        self.fixture, self.central = devices
        self.beacon = beacon = Beacon(Radio(self.fixture), "F0:F1:F2:F3:F4:F5", None, logging.getLogger("test"))
        # The virtual link routes by random address, so advertise from that for this test.
        advertise = beacon.radio._send

        async def send(command):
            if isinstance(command, hci.HCI_LE_Set_Advertising_Parameters_Command):
                command.own_address_type = hci.OwnAddressType.RANDOM
            await advertise(command)

        beacon.radio._send = send

    async def test_upgrade_reports_progress_then_switches_to_esphome(self):
        body = bytes(range(256)) * 32
        image = body + struct.pack("<I", ~zlib.crc32(body, 0xFFFFFFFF) & 0xFFFFFFFF)

        async def serve(reader, writer):
            await reader.readuntil(b"\r\n\r\n")
            writer.write(b"HTTP/1.1 200 OK\r\nContent-Length: %d\r\n\r\n" % len(image) + image)
            await writer.drain()
            writer.close()

        server = await asyncio.start_server(serve, "127.0.0.1", 0)
        url = "http://127.0.0.1:%d/fw" % server.sockets[0].getsockname()[1]
        beacon = self.beacon
        beacon.gatt.rate = 1e9
        beacon.stock.token = probe.TOKEN
        stop = asyncio.Event()
        task = asyncio.create_task(beacon.run(stop))
        plan = [
            ("verify", "A", probe.frame(0x02, probe.TOKEN), 0.5),
            ("wifi", "B", probe.frame(0x01, b'"net","password"'), 2.5),
            ("ota", "B", probe.frame(0x03, url.encode()), 5),
        ]
        lines = []
        await asyncio.wait_for(probe.probe(self.central, self.fixture.random_address,
                                           probe.Transcript(lines.append), plan, 0.5,
                                           own=hci.OwnAddressType.RANDOM), 60)
        stop.set()
        await task
        server.close()
        events = [json.loads(line) for line in lines]
        got = [e["data"] for e in events if e["kind"] == "notify"]
        self.assertEqual(got[:2], ["04ff020000", "020101"])
        self.assertEqual(got[2:], ["0203%02x" % p for p in [1, *range(5, 100, 5), 100, 100]])
        self.assertEqual(beacon.persona, "esphome")

    async def test_offline_setup_takes_the_fixture_from_pairing_to_configured(self):
        beacon, fixture, central = self.beacon, self.fixture, self.central
        beacon.command({"action": "pairing"})
        stop = asyncio.Event()
        task = asyncio.create_task(beacon.run(stop))
        await asyncio.sleep(3)
        lines = []
        plan = [step[:3] + (0.5,) for step in probe.steps() if step[0] != "wifi_scan"]
        plan.append(("wifi_scan", "B", probe.frame(0x07), 5))
        plan.sort(key=lambda step: step[0] == "mqtt")
        await asyncio.wait_for(
            probe.probe(central, fixture.random_address, probe.Transcript(lines.append), plan, 0.5,
                        own=hci.OwnAddressType.RANDOM), 60)
        stop.set()
        await task
        events = [json.loads(line) for line in lines]
        got = [e["data"] for e in events if e["kind"] == "notify"]
        self.assertEqual(got[0], "0708f5f4f3f2f1f0")
        self.assertEqual(got[1:7], ["04ff0f0200", "04ff020100", "04ff010000", "04ff020100", "04ff020000",
                                    "04ff090000"])
        self.assertTrue(any(data[2:4] == "07" for data in got[8:]))
        self.assertEqual(got[-1], "04ff020000")
        self.assertEqual(beacon.stock.mode, "configured")
        self.assertFalse(beacon.stock.connected)


    async def request(self, method, path, body=None, token="secret"):
        reader, writer = await asyncio.open_connection("127.0.0.1", self.port)
        data = b"" if body is None else json.dumps(body).encode()
        writer.write(f"{method} {path} HTTP/1.1\r\nAuthorization: Bearer {token}\r\n"
                     f"Content-Length: {len(data)}\r\n\r\n".encode() + data)
        reply = await reader.read()
        writer.close()
        head, _, body = reply.partition(b"\r\n\r\n")
        return int(head.split()[1]), json.loads(body)

    async def start_api(self):
        server = await api.serve(self.beacon, "secret", "127.0.0.1", 0)
        self.port = server.sockets[0].getsockname()[1]
        stop = asyncio.Event()
        task = asyncio.create_task(self.beacon.run(stop))

        async def finish():
            stop.set()
            await task
            server.close()

        self.addAsyncCleanup(finish)

    async def run_plan(self, plan):
        lines = []
        await asyncio.wait_for(probe.probe(self.central, self.fixture.random_address,
                                           probe.Transcript(lines.append), plan, 0.5,
                                           own=hci.OwnAddressType.RANDOM), 60)
        return [json.loads(line) for line in lines]

    async def events(self, after):
        return (await self.request("GET", f"/v1/events?after={after}"))[1]["events"]

    async def test_api_rejects_bad_requests_and_changes_nothing(self):
        await self.start_api()
        self.assertEqual((await self.request("GET", "/v1/info", token="wrong"))[0], 401)
        self.assertEqual((await self.request("GET", "/v1/nothing"))[0], 404)
        for path, body in (("reset", {"mode": "off"}), ("reset", {"mode": "configured", "token": "ab"}),
                           ("reset", {"mode": "pairing", "wifi_connected": True}), ("command", {"action": "x"}),
                           ("faults", {"drop_after": "z"}), ("faults", {"wifi_fail": "yes"}),
                           ("reset", {"mode": "configured", "values": {"co2_ppm": 1}})):
            self.assertEqual((await self.request("POST", "/v1/" + path, body))[0], 400, body)
        status = (await self.request("GET", "/v1/status"))[1]
        self.assertEqual(status["mode"], "configured")
        self.assertEqual(status["faults"], {"wifi_fail": False, "network_gone": False, "auth_reject": False, "drop_after": None})
        self.assertEqual((await self.request("GET", "/v1/info"))[1]["service_uuids"], ["a050", "a051", "a095"])

    async def test_api_reset_faults_and_events(self):
        await self.start_api()
        values = {"co2_ppm": 1234, "pm25_ugm3": 5, "pm10_ugm3": 6, "temp_c": 20.5, "humidity_pct": 40}
        code, status = await self.request("POST", "/v1/reset", {
            "mode": "configured", "token": probe.TOKEN.hex(), "wifi_connected": True, "values": values})
        self.assertEqual((code, status["wifi"], status["values"]["co2_ppm"]), (200, True, 1234))
        first = status["latest"]

        await self.request("POST", "/v1/faults", {"auth_reject": True})
        got = await self.run_plan([("verify", "A", probe.frame(0x02, probe.TOKEN), 0.5)])
        self.assertIn("04ff020100", [e.get("data") for e in got])
        await asyncio.sleep(0.5)

        await self.request("POST", "/v1/faults", {"auth_reject": False, "drop_after": "b:02"})
        mqtt = probe.frame(0x02, b"127.0.0.1,1883,user,hunter2")
        got = await self.run_plan([("verify", "A", probe.frame(0x02, probe.TOKEN), 0.5), ("mqtt", "B", mqtt, 1)])
        self.assertEqual([e["data"] for e in got if e["kind"] == "notify"], ["04ff020000"])

        events = await self.events(first)
        frame = next(e for e in events if e["event"] == "frame" and e["channel"] == "B")
        self.assertEqual((frame["mqtt_host"], frame["mqtt_port"]), ("127.0.0.1", "1883"))
        self.assertNotIn("hunter2", json.dumps(events))
        self.assertNotIn(probe.TOKEN.hex(), json.dumps(events))
        self.assertIn("drop_after", [e.get("cause") for e in events])
        self.assertIsNone((await self.request("GET", "/v1/status"))[1]["faults"]["drop_after"])

    async def test_a_restarting_fixture_goes_silent_then_accepts_a_new_connection(self):
        await self.start_api()
        await self.request("POST", "/v1/reset", {"mode": "configured", "token": probe.TOKEN.hex()})
        disconnections = []
        self.central.host.on("disconnection", lambda *a: disconnections.append(self.beacon.gatt.handle))
        plan = [("verify", "A", probe.frame(0x02, probe.TOKEN), 0.5),
                ("mqtt", "B", probe.frame(0x02, b"127.0.0.1,1883,u,p"), 2),
                ("after", "B", probe.frame(0x08), 1)]
        got = await self.run_plan(plan)
        # The reply arrives, then nothing: the central is never told that the link has gone.
        self.assertEqual([e["data"] for e in got if e["kind"] == "notify"], ["04ff020000", "04ff020000"])
        self.assertEqual(len(disconnections), 1)  # the central's own, at the end of the plan
        self.assertIn("restart after MQTT", [e.get("cause") for e in await self.events(0)])
        # Each later connection must get each reply once: nothing is left over from a dropped one.
        for _ in range(2):
            await self.request("POST", "/v1/reset", {"mode": "configured", "token": probe.TOKEN.hex()})
            got = await self.run_plan([("verify", "A", probe.frame(0x02, probe.TOKEN), 0.5),
                                       ("mqtt", "B", probe.frame(0x02, b"127.0.0.1,1883,u,p"), 2)])
            self.assertEqual([e["data"] for e in got if e["kind"] == "notify"], ["04ff020000", "04ff020000"])

    async def test_long_poll_returns_when_something_happens(self):
        await self.start_api()
        await asyncio.sleep(0.5)  # let the daemon report its starting mode
        latest = (await self.request("GET", "/v1/events"))[1]["latest"]
        waiting = asyncio.create_task(self.request("GET", f"/v1/events?after={latest}&wait_s=10"))
        await asyncio.sleep(0.2)
        self.assertFalse(waiting.done())
        await self.request("POST", "/v1/command", {"action": "persona", "value": "esphome"})
        _, reply = await asyncio.wait_for(waiting, 5)
        self.assertEqual((reply["events"][0]["event"], reply["events"][0]["persona"]), ("mode", "esphome"))


if __name__ == "__main__":
    unittest.main()
