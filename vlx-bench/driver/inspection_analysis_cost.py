#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Measure the server-side cost of loading and inspecting a snapshot with primitive data.

Timed in two separate phases because they do distinct work:

- **Open session**: read the snapshot and build indexes. Snapshots captured with
  heap.primitives=true include two extra sections (21 and 22), so the delta here
  reflects the cost of reading those sections.
- **Run five Inspections**: `/inspections`. Duplicate-string and empty-collection
  Inspections only execute when primitive data is present, so the delta here reflects
  both reading the extra data and running two additional Inspections.

Among the three cells, off_b is an A/A null control identical to off (both receive
the same kind of snapshot, so the expected difference is 0 by definition). Whatever
difference appears is the current noise floor; smaller deltas must not be treated
as real effects.
"""

import json
import statistics
import sys
import time
import urllib.error
import urllib.request


def delete(base, path):
    req = urllib.request.Request(base + path, method="DELETE")
    try:
        with urllib.request.urlopen(req, timeout=300):
            pass
    except urllib.error.HTTPError:
        pass


def post(base, path, payload):
    data = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(base + path, data=data,
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=300) as resp:
        return json.load(resp)


def get(base, path):
    with urllib.request.urlopen(base + path, timeout=300) as resp:
        return json.load(resp)


def timed(fn):
    t0 = time.perf_counter()
    value = fn()
    return (time.perf_counter() - t0) * 1000.0, value


def main():
    base = sys.argv[1] + "/api"
    snapshots = [("off", sys.argv[2]), ("off_b", sys.argv[3]), ("on", sys.argv[4])]
    rounds = int(sys.argv[5])

    open_ms = {name: [] for name, _ in snapshots}
    inspect_ms = {name: [] for name, _ in snapshots}
    savings = {}

    # Interleave configurations rather than running in blocks: machine state drifts over
    # several minutes, and block execution would attribute that drift to a single cell.
    #
    # **Close the session after every round.** Otherwise the server caches the analysis
    # result for that snapshot path in memory, and rounds 2+ measure a cache hit rather
    # than snapshot loading and Inspections. An earlier revision omitted the DELETE and
    # reported 0.8 ms to open and 0.6 ms to inspect a 10 MB snapshot -- bogus numbers.
    for _ in range(rounds):
        for name, path in snapshots:
            ms, session = timed(lambda: post(base, "/sessions/open", {"path": path}))
            sid = session.get("id")
            if not sid:
                print(f"Failed to open snapshot for {name}: {session}")
                return 1
            open_ms[name].append(ms)
            ms, report = timed(lambda: get(base, f"/sessions/{sid}/inspections"))
            inspect_ms[name].append(ms)
            savings[name] = report.get("totalSavings")
            delete(base, f"/sessions/{sid}")

    def med(values):
        return statistics.median(values) if values else float("nan")

    base_open = med(open_ms["off"])
    base_inspect = med(inspect_ms["off"])

    print("%-8s %14s %14s %12s" % ("Config", "Open Session", "5 Inspections", "Combined"))
    for name, _ in snapshots:
        o, i = med(open_ms[name]), med(inspect_ms[name])
        rel = ""
        if name != "off":
            rel = "%+.1f ms" % ((o + i) - (base_open + base_inspect))
        print("%-8s %11.1f ms %11.1f ms %12s" % (name, o, i, rel or "baseline"))

    aa = (med(open_ms["off_b"]) + med(inspect_ms["off_b"]))
    ref = base_open + base_inspect
    noise = abs(aa - ref) / ref * 100 if ref else 0.0
    print()
    print("Noise floor (A/A control off_b vs off): %.1f%% (%.1f ms). "
          "Smaller differences are indistinguishable from noise." % (noise, abs(aa - ref)))
    print("Estimated byte savings across five Inspections: off=%s, on=%s"
          % (savings.get("off"), savings.get("on")))
    return 0


if __name__ == "__main__":
    sys.exit(main())
