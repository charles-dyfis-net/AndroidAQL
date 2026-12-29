"""The simulator must behave as the real monitor did in every recorded session (about 95 s)."""
import asyncio
import json
import pathlib
import tempfile
import unittest

from airslice_beacon import compare, sessions

REFERENCE = pathlib.Path(__file__).parent / "stock-4.8.5-sessions.json"
SECRETS = {"token": bytes(range(16)), "wifi": ["Test Net", "not-a-real-password"]}


class MatchesTheMonitor(unittest.TestCase):
    def test_every_session(self):
        real = json.loads(REFERENCE.read_text())
        self.assertEqual(set(real), set(sessions.SESSIONS), "sessions without a recording, or the reverse")
        with tempfile.TemporaryDirectory() as folder:
            asyncio.run(sessions.virtual(folder, list(real), SECRETS))
            simulated = compare.recordings(folder)
        for name in real:
            with self.subTest(name):
                problems = compare.differences(real[name], simulated[name][-1])
                self.assertFalse(problems, "\n" + "\n".join(problems))


if __name__ == "__main__":
    unittest.main()
