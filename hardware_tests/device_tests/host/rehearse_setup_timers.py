"""Rehearse setup_timers.py: run it against the fixture's simulated monitor over a virtual link, with short timers."""
import asyncio, json, logging, os, sys, tempfile, time
from bumble import hci
from bumble.controller import Controller
from bumble.device import Device
from bumble.host import Host
from bumble.link import LocalLink
from bumble.transport.common import AsyncPipeSink
from airslice_beacon import stock
from airslice_beacon.daemon import Beacon
from airslice_beacon.radio import Radio
import setup_timers as runner

stock.UNCONNECTED_S, stock.AFTER_SESSION_S, stock.CEILING_S = 15.0, 18.0, 60.0

class SilentOnReset(Controller):
    def on_hci_reset_command(self, command):
        self.le_connections = {}
        return super().on_hci_reset_command(command)

async def main():
    link, devices = LocalLink(), []
    for address in ("F0:F1:F2:F3:F4:F5", "A0:A1:A2:A3:A4:A5"):
        controller = SilentOnReset(address, link=link, public_address=address)
        device = Device(address=address, host=Host(controller, AsyncPipeSink(controller)))
        await device.power_on()
        devices.append(device)
    monitor, central = devices
    beacon = Beacon(Radio(monitor), "F0:F1:F2:F3:F4:F5", None, logging.getLogger("test"))
    send = beacon.radio._send
    async def patched(command):
        if isinstance(command, hci.HCI_LE_Set_Advertising_Parameters_Command):
            command.own_address_type = hci.OwnAddressType.RANDOM
        await send(command)
    beacon.radio._send = patched
    command = beacon.stock._command
    beacon.stock._command = lambda ch, c, p: [] if ch == "B" and c == 1 and b"wrong-" in p else command(ch, c, p)
    task = asyncio.create_task(beacon.run(asyncio.Event()))
    folder = tempfile.mkdtemp()
    open(folder + "/wifi.txt", "w").write("Test Net\nsecret-password\n")
    json.dump(sys.argv[1].split(","), open(folder + "/queue.json", "w"))
    times = runner.Times(t1_min=18, t2_read=6, t2_min=20, t3_write=6, t3_min=20, tail=16, longest=60, confirm=3, quiet=5, wrong_wifi=4)
    r = runner.Runner(central, monitor.random_address, hci.OwnAddressType.RANDOM, folder, times)
    r.air.address = monitor.random_address.to_string(False).upper()
    job = asyncio.create_task(r.run())
    def hold():
        print("   [hold]"); beacon.stock.enter_pairing(time.monotonic()); beacon.changed.set()
    status = lambda: open(folder + "/status.txt").read() if os.path.exists(folder + "/status.txt") else ""
    mode = sys.argv[2] if len(sys.argv) > 2 else "normal"
    if mode == "early":            # T1, then the next hold lands inside T1's tail
        while "READY" not in status(): await asyncio.sleep(0.5)
        hold(); await asyncio.sleep(27); hold()
    elif mode == "midway":         # a second hold during the test must invalidate and requeue it
        while "READY" not in status(): await asyncio.sleep(0.5)
        hold(); await asyncio.sleep(14); hold()
    end = time.time() + 170
    while time.time() < end and r.queue():
        if mode == "normal" and "READY" in status():
            hold(); await asyncio.sleep(10)
        if mode == "midway" and "READY" in status():
            hold(); await asyncio.sleep(10)
        await asyncio.sleep(0.5)
    await asyncio.sleep(1)
    for name in os.listdir(folder):
        if name.endswith(".jsonl") and "secret-password" in open(f"{folder}/{name}").read(): print("LEAK", name)
    print("queue left:", r.queue(), folder)
    if job.done(): print("runner ended", job.exception())
    os._exit(0)
asyncio.run(main())
