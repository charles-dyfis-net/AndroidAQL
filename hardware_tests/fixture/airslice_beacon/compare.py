"""Compare what the simulator does in a session with recordings of the monitor.

  python3 -m airslice_beacon.compare show RECORDING...            describe recordings
  python3 -m airslice_beacon.compare build FOLDER REFERENCE       reduce recordings to a reference file
  python3 -m airslice_beacon.compare check REFERENCE FOLDER       compare simulated recordings with it

A recording is reduced to its replies, how the link ended, and the phases of what was broadcast. The
reduced form holds no address, token, network name or sensor reading, so it can be committed. The
simulator agrees when it matches one of the monitor's runs in kind and order, and its times fall
within the range of those runs, plus a margin.
"""
import json, pathlib, sys

REPLY_MARGIN, PHASE_MARGIN = 0.25, 1.5  # seconds
EDGE = 0.1  # a packet this soon after the link ended was already on its way
DEAF = 1.8  # after vanishing, the recorder's own radio needs about this long to come back


def load(path):
    with open(path) as lines:
        return [json.loads(line) for line in lines]


def broadcast(event):
    return "mibeacon" if event["type"] == "mibeacon" else event["flags"] + (":" + event["zero"] if event["zero"] else "")


def phases(adverts, start):
    """Runs of one kind of packet: [kind, begins, ends, packets]. Setup mode alternates two kinds: one run."""
    out = []
    for e in adverts:
        kind, t = broadcast(e), e["t"] - start
        if out and out[-1][0] == "mibeacon" and kind == "0a":
            out[-1][0] = "0a"  # listening began on the other half of the cycle
        if out and t - out[-1][2] < 5 and (kind == out[-1][0] or kind == "mibeacon" and out[-1][0].startswith("0a")):
            out[-1][2], out[-1][3] = t, out[-1][3] + 1
        else:
            out.append([kind, t, t, 1])
    return out


def reduce(events):
    """The behaviour in one recording."""
    replies, current = [], None
    for e in events:
        if e["kind"] == "write":
            current = [e["label"], []]
            replies.append((current, e["t"]))
        elif e["kind"] == "notify" and current:
            current[1].append((e["data"], round(e["t"] - replies[-1][1], 3)))
    ended = next((e for e in events if e["kind"] == "disconnected"), None)
    vanished = any(e["kind"] == "vanishing" for e in events)
    asked = vanished or next((e for e in events if e["kind"] == "disconnecting"), None)
    last_reply = max((e["t"] for e in events if e["kind"] == "notify"), default=0)
    opened = next((e["t"] for e in events if e["kind"] == "opened"), 0)
    during = [e for e in events if e["kind"] == "advert" and ended and opened <= e["t"] <= ended["t"]]
    after = [e for e in events if e["kind"] == "advert" and ended and e["t"] > ended["t"] + (DEAF if vanished else EDGE)]
    link = "none" if not ended else "we vanished" if vanished else "closed by us" if asked else f"lost, reason {ended['reason']}"
    first_silence = None
    if ended and not asked:
        first_silence = round(ended["t"] - last_reply, 2)
    for (_, got), _ in replies:
        if any("<networks>" in d for d, _ in got):
            got[1:] = got[-1:] if len(got) > 1 else []  # the number depends on the neighbourhood
    return {"replies": [r for r, _ in replies], "link": link, "lost_after_last_reply": first_silence,
            "during": [[k, round(a, 2), round(b, 2), n] for k, a, b, n in phases(during, opened)], "after": [[k, round(a, 2), round(b, 2), n] for k, a, b, n in phases(after, ended["t"] if ended else 0)],
            "problems": [e for e in events if e["kind"] in ("error", "write_error", "skipped")]}


def agrees(real, simulated):
    """The same in kind and order. A session too short to have heard a packet says nothing about them."""
    a, b = signature(real), signature(simulated)
    return a[:2] == b[:2] and a[3] == b[3] and (a[2] == b[2] or not a[2] or not b[2])


def signature(r):
    """What must match. A Wi-Fi scan's length depends on the neighbourhood."""
    kinds = [(label, "networks" if any("<networks>" in d for d, _ in got) else [d for d, _ in got])
             for label, got in r["replies"]]
    return kinds, r["link"], order(r["during"]), order(r["after"])


def order(runs):
    out = []
    for kind, *_ in runs:
        if not out or out[-1] != kind:
            out.append(kind)
    return out


def describe(r):
    lines = [f"    {label:18} " + ("; ".join(f"{d} at {t:.2f}" for d, t in got[:2]) + (f" ... {len(got)} replies" if len(got) > 2 else "")
             or "no reply") for label, got in r["replies"]]
    lines.append(f"    link {r['link']}" + (f", {r['lost_after_last_reply']} s after the last reply" if r["lost_after_last_reply"] else ""))
    for when in ("during", "after"):
        lines.append(f"    {when}: " + ", ".join(f"{k} {a:.1f}-{b:.1f} ({n})" for k, a, b, n in r[when]))
    lines += [f"    PROBLEM {p}" for p in r["problems"]]
    return "\n".join(lines)


def timing(real, simulated):
    """Times outside the range seen on the monitor."""
    out = []
    for n, (label, got) in enumerate(simulated["replies"]):
        for i, (_, t) in enumerate(got[:1]):
            seen = [r["replies"][n][1][i][1] for r in real]
            if not min(seen) - REPLY_MARGIN <= t <= max(seen) + REPLY_MARGIN:
                out.append(f"{label} answered after {t:.2f} s; monitor {min(seen):.2f}-{max(seen):.2f}")
    lost = [r["lost_after_last_reply"] for r in real if r["lost_after_last_reply"]]
    if lost and simulated["lost_after_last_reply"] and not min(lost) - 0.5 <= simulated["lost_after_last_reply"] <= max(lost) + 0.5:
        out.append(f"link lost {simulated['lost_after_last_reply']} s after the last reply; monitor {min(lost)}-{max(lost)}")
    first = lambda r: {k: next(a for kind, a, *_ in r["after"] if kind == k) for k, *_ in r["after"]}
    for kind, t in first(simulated).items():
        seen = [first(r)[kind] for r in real]
        if not min(seen) - PHASE_MARGIN <= t <= max(seen) + PHASE_MARGIN:
            out.append(f"{kind} first heard {t:.1f} s after the link ended; monitor {min(seen):.1f}-{max(seen):.1f}")
    return out


def recordings(folder):
    """{session: [reduced run, ...]} for every finished recording."""
    found = {}
    for path in sorted(pathlib.Path(folder).glob("*.jsonl")):
        events = load(path)
        if events and events[-1]["kind"] == "end":
            found.setdefault(events[0]["name"], []).append(reduce(events))
    return found


def differences(real, simulated):
    """What the simulated run does that no real run of the session did; empty when it agrees."""
    same = [r for r in real if agrees(r, simulated)]
    problems = timing(same, simulated) if same else ["different behaviour"]
    if problems:
        problems += ["  monitor\n" + describe(r) for r in real] + ["  simulator\n" + describe(simulated)]
    return problems


def main(action, *paths):
    if action == "show":
        for path in paths:
            print(pathlib.Path(path).name + "\n" + describe(reduce(load(path))))
    elif action == "build":
        runs = recordings(paths[0])
        with open(paths[1], "w") as out:  # one run per line, to keep changes readable
            out.write("{\n" + ",\n".join(f'"{name}": [\n' + ",\n".join(json.dumps(r) for r in runs[name]) + "]"
                                         for name in sorted(runs)) + "\n}\n")
        for name in sorted(runs):
            print(f"{name}: {len(runs[name])} run(s), {len({json.dumps(signature(r)) for r in runs[name]})} distinct")
    elif action == "check":
        real, bad = json.loads(pathlib.Path(paths[0]).read_text()), 0
        for name, runs in recordings(paths[1]).items():
            problems = differences(real[name], runs[-1]) if name in real else ["no recording of the monitor"]
            print(("DIFFERS " if problems else "AGREES  ") + name + "".join("\n    " + p for p in problems))
            bad += bool(problems)
        return bool(bad)


if __name__ == "__main__":
    sys.exit(main(*sys.argv[1:]) if len(sys.argv) > 2 else __doc__)
