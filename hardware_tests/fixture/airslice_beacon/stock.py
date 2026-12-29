"""How stock 4.8.5 behaves in pairing and provisioning. No I/O: time is passed in.

"observed" means recorded from a real unit on 26 to 28 December 2026 (captures/). "notes" means taken
from AndroidAQL's development notes and not re-recorded. "guess" means neither.
"""

import dataclasses

from . import payloads
from .payloads import Values

UNCONNECTED_S = 604.3    # observed twice: 601.5 and 602.0 s after the first packet
AFTER_SESSION_S = 603.3  # observed twice, 603.1 and 603.5 s, after any connection at all
CLOSING_S = 1.7          # observed, 1.5 to 1.9 s: silence, then one all-zero 0x08 frame
CEILING_S = 1797.0       # notes
ENTRY_SILENCE_S = 2.5    # observed, as are the other pairing timings
ENTRY_FE95_S = 1.0
CYCLE_S = 2.0
WARMUP_S = 6.0
CONNECTED_INTERVAL_MS = 75   # observed
REOPEN_S = 0.5               # observed: beacons 2.9 to 3.1 s after the link ends, telemetry at 4.0 s;
                             # before that, one last 0x88 packet at 0.3 to 0.4 s, or after
                             # setup a few 0x8A packets and one 0x08 frame
DROP_AFTER_MQTT_S = 0.75     # observed: silent this long after the MQTT reply
RESTART_AFTER_DROP_S = 0.85  # observed: the restart then takes this much longer to show
RESTART_ZERO_S = 1.3         # observed, 12 restarts: all values zero this long after a restart,
RESTART_BURST_S = 0.3        # with 1 to 3 packets at once and then the usual one a second,
RESTART_WARM_S = 6.2         # and CO2 zero until this long after it
REPLY_S = 0.1                # observed, 40 to 150 ms
SCAN_FIRST_S, SCAN_STEP_S = 3.0, 0.11  # observed, first reply after 2.8 to 3.3 s
WIFI_REPLY_S = 2.0           # observed in normal mode, 1.3 to 5.4 s
SETUP_WIFI_REPLY_S = 14.0    # observed in setup mode, 13.9 to 14.6 s in three runs
SETUP_WIFI_RESTART_S = 1.2   # observed: trying Wi-Fi in setup mode delays the restart by this, joined or refused
NETWORKS = b'"AirSlice Test Net",3,-40\t"AirSlice Test Guest",3,-58\t"AirSlice Test Open",0,-71\t'
SUPPORTED = {"A": {0x01, 0x02, 0x09}, "B": {0x01, 0x02, 0x03, 0x05, 0x06, 0x07, 0x08}}
ZERO = Values(co2_ppm=0, pm25_ugm3=0, pm10_ugm3=0, temp_c=0.0, humidity_pct=0.0)


@dataclasses.dataclass(frozen=True)
class Broadcast:
    connectable: bool
    interval_ms: float
    data: bytes


class Stock:
    # Called with (channel, command, payload) for each complete frame; a true result discards it.
    on_frame = None

    def __init__(self, own_address: str):
        self.address = own_address
        self.own = bytes.fromhex(own_address.split("/")[0].replace(":", ""))
        self.mac = payloads.payload_mac(own_address)
        self.mode = "configured"  # or "pairing", "off"
        self.token = None
        self.wifi_works = True
        self.network_gone = False
        self.can_rejoin = False  # holds details that work, for when the network comes back
        self.auth_reject = False
        self.wifi_connected = False
        self.upgrade_url = None
        self.connected = False
        self._new_session()
        self.entry = self.window = 0.0
        self.deadline = None
        self.zero_until = 0.0    # all-zero 0x08 or 0x88 frames
        self.zero_flags = 0x08
        self.quiet_until = 0.0
        self.warm_until = 0.0
        self.lingering = None    # flags still broadcast for a moment before setup mode reopens

    def _new_session(self):
        self.bound = self.authorized = self.provisioned = self.tried_wifi = False
        self._partial = {}

    def reset(self):
        """Forget everything: configured, unbound, Wi-Fi not joined."""
        self.__init__(self.address)

    # Mode changes ---------------------------------------------------------

    def enter_pairing(self, now: float):
        """What holding the touch bar for 7 seconds does."""
        self.mode, self.entry, self.window = "pairing", now, now
        self.deadline = now + UNCONNECTED_S
        self.lingering = None
        self.wifi_connected = False
        self.quiet_until = self.zero_until = self.warm_until = 0.0

    def enter_configured(self):
        self.mode, self.deadline = "configured", None
        self.quiet_until = self.zero_until = self.warm_until = 0.0

    def connect(self):
        self.connected = True
        self._new_session()

    def disconnect(self, now: float):
        if not self.connected:
            return
        self.connected = False
        if self.provisioned:
            tried_in_setup = self.tried_wifi and self.mode == "pairing"
            self.enter_configured()
            self.quiet_until = now + 0.7 + (SETUP_WIFI_RESTART_S if tried_in_setup else 0)
            self._restarted(self.quiet_until)
        elif self.bound if self.mode == "pairing" else not self.wifi_connected:
            # Abandoned setup; or any connection at all to a configured unit that is off Wi-Fi, even
            # one that sent nothing. On Wi-Fi, not even a refused bind changes anything. (Observed.)
            flags = 0x8A if self.mode == "pairing" else 0x88
            self.enter_pairing(now + REOPEN_S)
            self.lingering = flags
        elif self.mode == "pairing":
            self.deadline = min(now + AFTER_SESSION_S, self.window + CEILING_S)
        self._new_session()

    def set_network_gone(self, gone: bool):
        """Switch the network off or on. The real unit rejoins by itself; how soon was not measured."""
        if gone and not self.network_gone:
            self.can_rejoin = self.can_rejoin or self.wifi_connected
            self.wifi_connected = False
        elif self.network_gone and not gone:
            self.wifi_connected = self.can_rejoin and self.mode == "configured"
        self.network_gone = gone

    def reboot(self, now: float):
        """After an upgrade: silence, all-zero frames, then CO2 warming up (observed)."""
        self.connected = False
        self._new_session()
        self.enter_configured()
        self.quiet_until = now + 3.3
        self._restarted(self.quiet_until)

    def _restarted(self, at: float):
        self.zero_flags, self.zero_until = 0x88, at + RESTART_ZERO_S
        self.warm_until = at + RESTART_WARM_S

    # Advertising ----------------------------------------------------------

    def _telemetry(self, flags: int, values: Values) -> bytes:
        return payloads.stock(values, self.mac, flags)

    def broadcast(self, now: float, values: Values, idle_ms: float):
        """What to advertise at this moment, or None for silence."""
        if self.connected:
            if self.bound and self.mode == "pairing":
                return Broadcast(True, CONNECTED_INTERVAL_MS, self._telemetry(0x8A, values))
            # Without a bind a configured unit carries on; a pairing one is silent (both observed).
            return Broadcast(True, idle_ms, self._telemetry(0x88, values)) if self.mode == "configured" else None
        if self.mode == "pairing" and now >= self.deadline:
            self.mode = "off"
            self.quiet_until = now + CLOSING_S
            self.zero_flags, self.zero_until = 0x08, self.quiet_until + 0.1
        if now < self.zero_until:
            if now < self.quiet_until:
                return None
            settled = self.zero_flags == 0x88 and now >= self.quiet_until + RESTART_BURST_S
            return Broadcast(True, idle_ms if settled else 140, self._telemetry(self.zero_flags, ZERO))
        if self.mode == "off" or now < self.quiet_until:
            return None
        if self.mode == "configured":
            if now < self.warm_until:
                values = dataclasses.replace(values, co2_ppm=0)
            return Broadcast(True, idle_ms, self._telemetry(0x88, values))

        elapsed = now - self.entry
        if -0.2 <= elapsed < 0 and self.lingering == 0x88:
            return Broadcast(True, idle_ms, self._telemetry(0x88, values))
        if elapsed < -REOPEN_S / 2 and self.lingering == 0x8A:
            return Broadcast(True, CONNECTED_INTERVAL_MS, self._telemetry(0x8A, values))
        if 0 <= elapsed < 0.1 and self.lingering == 0x8A:
            return Broadcast(True, 140, self._telemetry(0x08, values))  # live readings, not zeros
        if elapsed < ENTRY_SILENCE_S:
            return None
        elapsed -= ENTRY_SILENCE_S
        if elapsed < ENTRY_FE95_S:
            return Broadcast(True, 125, payloads.mibeacon(0, self.own, self.mac))
        cycle, phase = divmod(elapsed - ENTRY_FE95_S, CYCLE_S)
        if phase >= CYCLE_S / 2:
            return Broadcast(True, 125, payloads.mibeacon(int(cycle) + 1, self.own, self.mac))
        if elapsed - ENTRY_FE95_S < WARMUP_S:
            values = dataclasses.replace(values, co2_ppm=0)
        return Broadcast(True, 330, self._telemetry(0x0A, values))

    # GATT -----------------------------------------------------------------

    def write(self, channel: str, chunk: bytes, now: float):
        """Take one characteristic write; return [(delay_s, channel, reply)]."""
        buffer = self._partial.pop(channel, b"") + chunk
        if len(buffer) - 1 < buffer[0]:
            self._partial[channel] = buffer
            return []
        length = buffer[0]
        if length < 1:
            return []
        frame = buffer[: length + 1]
        if self.on_frame and self.on_frame(channel, frame[1], frame[2:]):
            return []
        return self._command(channel, frame[1], frame[2:])

    def _command(self, channel: str, command: int, payload: bytes):
        def ack(status, cmd=command):
            return [(REPLY_S, channel, bytes([0x04, 0xFF, cmd, status, 0x00]))]

        # Until it is authorized, a configured unit refuses everything alike, even commands it does
        # not have and the time sync that a pairing one accepts (observed, 28 December).
        if self.mode == "configured" and not self.authorized and (channel, command) not in (("A", 1), ("A", 2)):
            return ack(1)
        if command not in SUPPORTED[channel]:
            return ack(2)
        if channel == "A":
            if command == 0x09:
                return ack(0)
            if len(payload) != 16:
                return ack(1)
            if command == 0x01:
                # A configured unit refuses a new token; see disconnect() for what follows.
                self.bound = True
                if self.mode == "configured":
                    return ack(1)
                self.token = payload
                return ack(0)
            if payload != self.token or self.auth_reject:
                return ack(1)
            self.authorized = True
            return ack(0)

        # Only a pairing unit answers this without authorization (both observed).
        if command == 0x08 and (self.authorized or self.mode == "pairing"):
            return [(REPLY_S, "B", bytes([0x07, 0x08]) + self.own[::-1])]
        if not self.authorized:
            return ack(1)
        if command == 0x07:
            chunks = [NETWORKS[i : i + 16] for i in range(0, len(NETWORKS), 16)]
            return [
                (SCAN_FIRST_S + n * SCAN_STEP_S, "B", bytes([len(c) + 3, 0x07, len(chunks), n + 1]) + c)
                for n, c in enumerate(chunks)
            ]
        if command == 0x02:
            if len(payload.split(b",")) < 4:
                return ack(1)
            self.provisioned = True
            return ack(0)
        if command == 0x01:  # Wi-Fi credentials; a failure sends nothing and leaves it off Wi-Fi (observed)
            self.tried_wifi = not self.network_gone  # with no network to try, the restart is not delayed
            self.can_rejoin = payload.startswith(b'"') and self.wifi_works
            self.wifi_connected = self.can_rejoin and not self.network_gone
            if not self.wifi_connected:
                return []
            delay = SETUP_WIFI_REPLY_S if self.mode == "pairing" else WIFI_REPLY_S
            return [(delay, "B", bytes([0x02, 0x01, 0x01]))]
        if command == 0x03:
            if not self.wifi_connected:
                return [(REPLY_S, "B", bytes([0x02, 0x03, 0xFF]))]
            self.upgrade_url = payload.decode("utf-8", "replace")  # the server picks this up
            return []
        if command == 0x05:
            return [(REPLY_S, "B", bytes([0x03, 0x05, 0x0F, 0x00]))]
        return ack(2)  # 0x06, history type
