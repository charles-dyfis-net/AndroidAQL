import unittest

from airslice_beacon.payloads import Values
from airslice_beacon.stock import Stock

OWN = "F0:F1:F2:F3:F4:F5"
TOKEN = bytes(range(16))


def replies(stock, channel, frame, now=0.0):
    return [data.hex() for _, _, data in stock.write(channel, frame, now)]


def seen(stock, now):
    wanted = stock.broadcast(now, Values(), 1022.5)
    if wanted is None:
        return None
    data = wanted.data.hex()
    return "fe95" if "1695a0" in data else data[14:16]


class Provisioning(unittest.TestCase):
    def setUp(self):
        self.stock = Stock(OWN)
        self.stock.enter_pairing(0)
        self.stock.connect()

    def authorize(self):
        replies(self.stock, "A", b"\x11\x01" + TOKEN)
        replies(self.stock, "A", b"\x11\x02" + TOKEN)

    def test_replies_recorded_from_the_real_unit(self):
        s = self.stock
        self.assertEqual(replies(s, "B", b"\x01\x08"), ["0708f5f4f3f2f1f0"])
        self.assertEqual(replies(s, "A", b"\x01\x0f"), ["04ff0f0200"])
        self.assertEqual(replies(s, "A", b"\x11\x02" + TOKEN), ["04ff020100"])
        self.assertEqual(replies(s, "A", b"\x11\x01" + TOKEN), ["04ff010000"])
        self.assertEqual(replies(s, "A", b"\x11\x02" + bytes(16), 1), ["04ff020100"])
        self.assertEqual(replies(s, "A", b"\x11\x02" + TOKEN, 5), ["04ff020000"])
        self.assertEqual(replies(s, "A", b"\x05\x09abcd"), ["04ff090000"])

    def test_long_frames_are_reassembled(self):
        self.authorize()
        frame = b"\x13\x02127.0.0.1,1883,u,p"
        self.assertEqual(replies(self.stock, "B", frame[:8]), [])
        self.assertEqual(replies(self.stock, "B", frame[8:]), ["04ff020000"])
        self.assertTrue(self.stock.provisioned)

    def test_channel_b_needs_authorization(self):
        self.assertEqual(replies(self.stock, "B", b"\x01\x07"), ["04ff070100"])
        self.assertEqual(replies(self.stock, "B", b"\x01\x02"), ["04ff020100"])

    def test_provisioning_ends_configured_with_zeros_first(self):
        self.authorize()
        self.assertEqual(seen(self.stock, 1), "8a")
        replies(self.stock, "B", b"\x13\x02127.0.0.1,1883,u,p")
        self.stock.disconnect(10)
        self.assertEqual(self.stock.mode, "configured")
        self.assertIsNone(seen(self.stock, 10.5))
        self.assertEqual(seen(self.stock, 12), "88")
        self.assertIn("13020000", self.stock.broadcast(15, Values(), 1022.5).data.hex())
        self.assertNotIn("13020000", self.stock.broadcast(20, Values(), 1022.5).data.hex())

    def test_abandoned_setup_restarts_the_window(self):
        self.authorize()
        self.stock.disconnect(100)
        self.assertEqual(seen(self.stock, 100.2), "8a")
        self.assertEqual(seen(self.stock, 100.55), "08")
        self.assertNotIn("13020000", self.stock.broadcast(100.55, Values(), 1022.5).data.hex())
        self.assertIsNone(seen(self.stock, 102.9))
        self.assertEqual(seen(self.stock, 103.1), "fe95")
        self.assertEqual(seen(self.stock, 104.1), "0a")

    def test_pairing_left_alone_goes_silent(self):
        stock = Stock(OWN)
        stock.enter_pairing(0)
        self.assertIsNone(seen(stock, 1))
        self.assertEqual(seen(stock, 3), "fe95")
        self.assertEqual(seen(stock, 4), "0a")
        self.assertEqual(seen(stock, 5), "fe95")
        self.assertIsNotNone(seen(stock, 604))
        self.assertIsNone(seen(stock, 604.5))
        self.assertEqual(seen(stock, 606.25), "08")
        self.assertIsNone(seen(stock, 607))
        self.assertEqual(stock.mode, "off")

    def test_any_connection_restarts_the_idle_limit(self):
        self.stock.disconnect(300)
        self.assertIsNotNone(seen(self.stock, 903))
        self.assertIsNone(seen(self.stock, 903.5))
        self.assertEqual(self.stock.mode, "off")

    def test_a_configured_unit_refuses_a_new_token(self):
        self.authorize()
        self.stock.disconnect(0)
        self.stock.enter_configured()
        self.stock.connect()
        self.assertEqual(replies(self.stock, "A", b"\x11\x01" + bytes(16), 10), ["04ff010100"])
        self.assertEqual(seen(self.stock, 10), "88")
        self.assertEqual(replies(self.stock, "A", b"\x11\x02" + TOKEN, 20), ["04ff020000"])

    def test_a_configured_unit_refuses_everything_until_authorized(self):
        self.stock.enter_configured()
        self.stock.connect()
        for channel, frame, wanted in (("A", b"\x05\x09abcd", "04ff090100"), ("A", b"\x01\x0f", "04ff0f0100"),
                                       ("B", b"\x01\x0f", "04ff0f0100"), ("B", b"\x01\x07", "04ff070100")):
            self.assertEqual(replies(self.stock, channel, frame), [wanted])

    def test_a_repeated_frame_is_answered_again(self):
        for _ in range(2):
            self.assertEqual(replies(self.stock, "A", b"\x05\x09abcd"), ["04ff090000"])

    def test_only_a_pairing_unit_gives_its_address_without_authorization(self):
        self.stock.enter_configured()
        self.stock.connect()
        self.assertEqual(replies(self.stock, "B", b"\x01\x08"), ["04ff080100"])
        self.stock.enter_pairing(0)
        self.stock.connect()
        self.assertTrue(replies(self.stock, "B", b"\x01\x08")[0].startswith("0708"))

    def test_upgrade_needs_wifi(self):
        self.authorize()
        self.assertEqual(replies(self.stock, "B", b"\x09\x03http://a"), ["0203ff"])
        self.assertEqual(replies(self.stock, "B", b'\x08\x01"a","b"'), ["020101"])
        self.assertEqual(replies(self.stock, "B", b"\x0a\x03http://ab"), [])
        self.assertEqual(self.stock.upgrade_url, "http://ab")

    def test_rejoins_when_the_network_returns_only_if_it_had_joined(self):
        for joined in (True, False):
            stock = Stock(OWN)
            stock.wifi_connected = joined
            stock.set_network_gone(True)
            self.assertFalse(stock.wifi_connected)
            stock.set_network_gone(False)
            self.assertEqual(stock.wifi_connected, joined)

    def test_a_connection_that_sends_nothing_reopens_pairing_off_wifi(self):
        stock = Stock(OWN)
        stock.connect()
        stock.disconnect(10)
        self.assertEqual(seen(stock, 14.1), "0a")

    def test_a_refused_bind_reopens_pairing_only_off_wifi(self):
        for joined, mode in ((False, "pairing"), (True, "configured")):
            stock = Stock(OWN)
            stock.wifi_connected = joined
            stock.connect()
            self.assertEqual(replies(stock, "A", b"\x11\x01" + TOKEN), ["04ff010100"])
            self.assertEqual(seen(stock, 9), "88")
            stock.disconnect(10)
            self.assertEqual(stock.mode, mode)
            self.assertEqual(seen(stock, 14.1), "0a" if mode == "pairing" else "88")


if __name__ == "__main__":
    unittest.main()
