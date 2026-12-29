import asyncio
import logging
import unittest
from unittest import mock

from bumble import hci

from bumble.controller import Controller
from bumble.device import Device
from bumble.host import Host
from bumble.link import LocalLink
from bumble.transport.common import AsyncPipeSink

from airslice_beacon import payloads, radio, scanner
from airslice_beacon.daemon import Beacon
from airslice_beacon.payloads import Values
from airslice_beacon.radio import Radio
from airslice_beacon.scenarios import Scenario

SAMPLE = Values(co2_ppm=1145, pm25_ugm3=12, pm10_ugm3=19, temp_c=22.5, humidity_pct=43.2, battery_pct=94)


class Payloads(unittest.TestCase):
    def test_scan_response_carries_only_the_test_name(self):
        self.assertEqual(radio.scan_response("stock"), b"\x15\x09AirSlice TestMonitor")
        self.assertEqual(radio.scan_response("esphome"), b"")

    def test_stock_vector(self):
        mac = bytes.fromhex("02A051000001")
        self.assertEqual(
            payloads.stock(SAMPLE, mac),
            bytes.fromhex("0201061B1650A0882401000051A0020104E100B00112040C00130013027904"),
        )

    def test_esphome_vector(self):
        self.assertEqual(
            payloads.esphome(SAMPLE),
            bytes.fromhex("020106151651A040015E02CA0803E0100D0C000E1300127904"),
        )

    def test_payload_mac_is_radio_address_minus_two(self):
        self.assertEqual(payloads.payload_mac("DC:A6:32:00:01:00"), bytes.fromhex("DCA6320000FE"))


class Scenarios(unittest.TestCase):
    def test_duty_cycle(self):
        scenario = Scenario("duty-cycle", on_s=10, off_s=20)
        self.assertIsNotNone(scenario.at(9))
        self.assertIsNone(scenario.at(10))
        self.assertIsNotNone(scenario.at(30))

    def test_alert_spike(self):
        scenario = Scenario("alert-spike")
        self.assertGreater(scenario.at(100).co2_ppm, 1000)
        self.assertGreater(scenario.at(200).co2_ppm, 2000)
        self.assertLess(scenario.at(270).co2_ppm, 850)

    def test_replay_once_and_looped(self):
        row = {"delta_sec": "5", "co2_ppm": "700", "pm25_ugm3": "1", "pm10_ugm3": "2",
               "temp_c": "20", "humidity_pct": "40"}
        self.assertIsNone(Scenario("replay", rows=[row]).at(6))
        self.assertEqual(Scenario("replay", rows=[row], loop=True).at(6).co2_ppm, 700)


class OnVirtualRadio(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        link = LocalLink()
        devices = []
        self.controllers = {}
        for name, address in (("fixture", "F0:F1:F2:F3:F4:F5"), ("phone", "A0:A1:A2:A3:A4:A5")):
            controller = Controller(name, link=link, public_address=address)
            device = Device(address=address, host=Host(controller, AsyncPipeSink(controller)))
            await device.power_on()
            devices.append(device)
            self.controllers[name] = controller
        self.fixture, self.phone = devices
        self.seen = []
        self.phone.on("advertisement", lambda a: self.seen.append(bytes(a.data_bytes)))
        await self.phone.start_scanning(filter_duplicates=False)
        self.beacon = Beacon(Radio(self.fixture), "F0:F1:F2:F3:F4:F5", None, logging.getLogger("test"))

    async def run_for(self, seconds):
        stop = asyncio.Event()
        task = asyncio.create_task(self.beacon.run(stop))
        await asyncio.sleep(seconds)
        stop.set()
        await task

    async def test_both_personas_are_received(self):
        # Bumble's virtual controller only transmits ADV_IND, so force it for delivery checks.
        connectable = {key: (radio.Parameters.AdvertisingType.ADV_IND, low, high)
                       for key, (_, low, high) in radio.MODES.items()}
        with mock.patch.dict(radio.MODES, connectable):
            for persona, uuid in (("stock", "50a0"), ("esphome", "51a0")):
                self.beacon.command({"action": "persona", "value": persona})
                self.seen.clear()
                await self.run_for(2.5)
                self.assertTrue(self.seen, persona)
                self.assertTrue(all(uuid in data.hex() for data in self.seen), persona)

    async def test_scanner_records_each_report_from_the_fixture(self):
        await self.phone.stop_scanning()
        # Report like a legacy scan on the Pi does, not in the extended format.
        self.controllers["phone"].le_features &= ~hci.LeFeatureMask.LE_EXTENDED_ADVERTISING
        recorder = scanner.Recorder()
        scan = asyncio.create_task(scanner.scan(self.phone, 3, False, recorder))
        await self.run_for(2.5)
        await scan
        self.assertEqual(recorder.addresses, {"F0:F1:F2:F3:F4:F5"})
        self.assertGreater(len(recorder.records), 1)
        self.assertIn("F0:F1:F2:F3:F4:F5 ADV_IND", recorder.summary())

    async def test_advertising_type_follows_persona(self):
        sent = []
        real = self.fixture.send_sync_command

        async def record(command):
            sent.append(command)
            return await real(command)

        with mock.patch.object(self.fixture, "send_sync_command", record):
            for persona, kind in (("stock", "ADV_IND"), ("esphome", "ADV_NONCONN_IND")):
                self.beacon.command({"action": "persona", "value": persona})
                sent.clear()
                await self.run_for(0.5)
                parameters = [c for c in sent if isinstance(c, hci.HCI_LE_Set_Advertising_Parameters_Command)]
                self.assertEqual([c.advertising_type for c in parameters],
                                 [radio.Parameters.AdvertisingType[kind]])

    async def test_stop_silences_the_radio(self):
        self.beacon.command({"action": "stop"})
        await self.run_for(1.5)
        self.assertEqual(self.seen, [])

    async def test_replies_reflect_the_applied_change(self):
        stop = asyncio.Event()
        task = asyncio.create_task(self.beacon.run(stop))
        for request, advertising, uuid in (
            ({"action": "persona", "value": "esphome"}, True, "51a0"),
            ({"action": "persona", "value": "stock"}, True, "50a0"),
            ({"action": "stop"}, False, None),
        ):
            self.beacon.command(request)
            await asyncio.wait_for(self.beacon.applied.wait(), 1)
            status = self.beacon.status()
            self.assertEqual(status["advertising"], advertising)
            if uuid:
                self.assertIn(uuid, status["pdu_hex"])
            else:
                self.assertIsNone(status["pdu_hex"])
        stop.set()
        await task


if __name__ == "__main__":
    unittest.main()
