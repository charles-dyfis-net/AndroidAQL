import asyncio
import json
import unittest

from bumble import hci
from bumble.controller import Controller
from bumble.device import Device
from bumble.gatt import Characteristic, CharacteristicValue, Service
from bumble.host import Host
from bumble.link import LocalLink
from bumble.transport.common import AsyncPipeSink

from airslice_beacon import probe


class Probe(unittest.IsolatedAsyncioTestCase):
    async def test_records_the_replies_to_each_write(self):
        link = LocalLink()
        devices = []
        for address in ("F0:F1:F2:F3:F4:F5", "A0:A1:A2:A3:A4:A5"):
            controller = Controller(address, link=link, public_address=address)
            device = Device(address=address, host=Host(controller, AsyncPipeSink(controller)))
            await device.power_on()
            devices.append(device)
        monitor, central = devices

        notifies = {}
        chars = []
        for channel, (write, notify) in probe.CHANNELS.items():
            out = Characteristic(f"{notify}-554a-4546-5542-46534450464d", Characteristic.Properties.NOTIFY,
                                 Characteristic.READABLE)
            notifies[channel] = out

            async def on_write(connection, value, out=out):
                await monitor.notify_subscribers(out, bytes([4, 0xFF, value[1], 0, 0]))

            chars.append(out)
            chars.append(Characteristic(f"{write}-554a-4546-5542-46534450464d", Characteristic.Properties.WRITE,
                                        Characteristic.WRITEABLE, CharacteristicValue(write=on_write)))
        monitor.add_service(Service("22210000-554a-4546-5542-46534450464d", chars))
        await monitor.start_advertising()

        lines = []
        plan = [("bind", "A", probe.frame(0x01, probe.TOKEN), 0.3), ("mac", "B", probe.frame(0x08), 0.3)]
        try:
            await asyncio.wait_for(
                probe.probe(central, monitor.random_address, probe.Transcript(lines.append), plan, 0.2,
                            own=hci.OwnAddressType.RANDOM), 30)
        except TimeoutError:
            print("\n".join(l[:160] for l in lines))
            raise
        events = [json.loads(line) for line in lines]
        self.assertEqual([(e["channel"], e["data"]) for e in events if e["kind"] == "notify"],
                         [("A", "04ff010000"), ("B", "04ff080000")])


if __name__ == "__main__":
    unittest.main()
