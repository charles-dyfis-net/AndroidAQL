"""Scenarios map elapsed seconds to sensor values, or None while the monitor is absent."""

import csv
import json
import random

from .payloads import Values

UPDATE_S = 5


def _steady(elapsed: float) -> Values:
    rng = random.Random(int(elapsed // UPDATE_S))
    return Values(
        co2_ppm=600 + rng.randint(-20, 20),
        pm25_ugm3=rng.randint(2, 4),
        pm10_ugm3=rng.randint(3, 6),
        temp_c=round(22.4 + rng.choice([-0.1, 0.0, 0.1]), 2),
        humidity_pct=round(43.0 + rng.choice([-0.2, 0.0, 0.2]), 2),
    )


def _alert_spike(elapsed: float) -> Values:
    t = int(elapsed // UPDATE_S) * UPDATE_S
    base = _steady(elapsed)
    if t < 60 or t >= 300:
        return base
    co2 = 1400 if t < 150 else 2300 if t < 240 else 700
    return Values(**{**base.__dict__, "co2_ppm": co2})


def parse_replay(path: str) -> list[dict]:
    """Read CSV or JSONL rows. Runs in the CLI, so the daemon never opens user paths."""
    with open(path, newline="") as handle:
        if path.endswith((".jsonl", ".json")):
            return [json.loads(line) for line in handle if line.strip()]
        return list(csv.DictReader(handle))


class Scenario:
    NAMES = ("steady", "alert-spike", "absent", "duty-cycle", "replay")

    def __init__(self, name="steady", on_s=300, off_s=300, rows=None, loop=False):
        if name not in self.NAMES:
            raise ValueError(f"unknown scenario {name!r}")
        if on_s <= 0 or off_s <= 0:
            raise ValueError("on and off times must be positive")
        self.name, self.on_s, self.off_s, self.loop = name, on_s, off_s, loop
        self.rows = rows or []
        self._timeline = []
        end = 0.0
        for row in self.rows:
            duration = float(row.get("delta_sec") or row.get("interval_sec") or UPDATE_S)
            if duration <= 0:
                raise ValueError("replay intervals must be positive")
            values = Values(
                co2_ppm=int(float(row["co2_ppm"])),
                pm25_ugm3=int(float(row["pm25_ugm3"])),
                pm10_ugm3=int(float(row["pm10_ugm3"])),
                temp_c=float(row["temp_c"]),
                humidity_pct=float(row["humidity_pct"]),
                battery_pct=int(float(row.get("battery_pct") or 94)),
            )
            end += duration
            self._timeline.append((end, values))
        if name == "replay" and not self._timeline:
            raise ValueError("replay needs at least one row")

    def to_dict(self) -> dict:
        return {"name": self.name, "on_s": self.on_s, "off_s": self.off_s, "rows": self.rows, "loop": self.loop}

    def at(self, elapsed: float) -> Values | None:
        if self.name == "absent":
            return None
        if self.name == "duty-cycle":
            return _steady(elapsed) if elapsed % (self.on_s + self.off_s) < self.on_s else None
        if self.name == "alert-spike":
            return _alert_spike(elapsed)
        if self.name == "replay":
            total = self._timeline[-1][0]
            if self.loop:
                elapsed %= total
            return next((values for end, values in self._timeline if elapsed < end), None)
        return _steady(elapsed)
