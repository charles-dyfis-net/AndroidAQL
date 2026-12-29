"""Run the fixture beside this file under private identifiers. Started by start_private_simulator.sh."""
import os, sys, time
HERE = os.path.dirname(os.path.abspath(__file__))
for name in [m for m in sys.modules if m.startswith("airslice_beacon")]:
    del sys.modules[name]
sys.path.insert(0, HERE)
from airslice_beacon import payloads
payloads.STOCK_UUID, payloads.ESPHOME_UUID, payloads.MIBEACON_UUID = 0xA060, 0xA061, 0xA065
from airslice_beacon import radio
radio.DEVICE_NAME = "TokenRig"
from airslice_beacon import api, stock
from airslice_beacon.cli import main
api.DEVICE_NAME = radio.DEVICE_NAME
assert stock.__file__.startswith(HERE)

if zero_seconds := float(os.environ.get("ZERO_SECONDS", "0")):
    disconnect = stock.Stock.disconnect

    def stretched(self, now):
        was_set_up = self.connected and self.provisioned
        disconnect(self, now)
        if was_set_up:
            self.zero_until = self.quiet_until + zero_seconds
            self.warm_until = max(self.warm_until, self.zero_until)
    stock.Stock.disconnect = stretched
    broadcast = stock.Stock.broadcast

    def zeros_while_connected(self, now, values, idle_ms):
        if self.connected and self.mode == "configured" and now < self.zero_until:
            values = stock.ZERO
        return broadcast(self, now, values, idle_ms)
    stock.Stock.broadcast = zeros_while_connected

folder = HERE + "/run/"
os.makedirs(folder, exist_ok=True)
main(["--socket", folder + "sock", "daemon", "--state", folder + "state.json", "--log", folder + "log.jsonl",
      "--token", folder + "token", "--port", "8738"])
