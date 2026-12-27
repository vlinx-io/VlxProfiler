#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Label the benchmark runs produced by interference_probe.sh and check whether the
clean-subset filter makes accurate keep/drop decisions.

Labels are objective: how much each run's time interval (measured in system uptime)
overlaps with the CPU-hog windows.
Runs with >= 90% overlap are labeled "fully hogged", <= 10% overlap "fully quiet",
and anything in between "partial overlap". Because either decision is defensible on
partial-overlap runs, accuracy is evaluated on the two extremes:
  - Fully quiet runs should be kept (dropping one is a false reject)
  - Fully hogged runs should be dropped (keeping one is a false keep)

Usage:
    python3 vlx-bench/probes/interference_check.py vlx-bench/results/<batch_name>
"""

import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "driver"))
from clean_view import cell_clean_set, load_runs  # noqa: E402


def hog_windows(path):
    """Read on/off timestamps into a list of intervals. An unclosed trailing interval extends to infinity."""
    windows = []
    start = None
    for line in Path(path).read_text(encoding="utf-8").splitlines():
        parts = line.split()
        if len(parts) != 2:
            continue
        kind, t = parts[0], float(parts[1])
        if kind == "on":
            start = t
        elif kind == "off" and start is not None:
            windows.append((start, t))
            start = None
    if start is not None:
        windows.append((start, float("inf")))
    return windows


def overlap_fraction(a, b, windows):
    """Return the fraction of [a, b) that falls inside the hog windows."""
    span = b - a
    if span <= 0:
        return 0.0
    hit = 0.0
    for s, e in windows:
        hit += max(0.0, min(b, e) - max(a, s))
    return min(1.0, hit / span)


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    result_dir = Path(sys.argv[1])
    windows = hog_windows(result_dir / "hog-windows.txt")
    runs = load_runs(result_dir)

    by_cell = {}
    for r in runs:
        by_cell.setdefault((r["workload"], r["config"]), []).append(r)

    kept_ids = set()
    for cell, cell_runs in by_cell.items():
        _, _, clean = cell_clean_set(cell_runs)
        for r in clean:
            kept_ids.add((r["workload"], r["config"], r["fork"]))

    print(f"Hog windows ({len(windows)} total):")
    for s, e in windows:
        print(f"  uptime {s:.0f}s to {e:.0f}s")
    print()
    print("| Workload | Config | Fork | Hog Overlap | CPU s / Wall s | Invol CtxSw / s | Verdict |")
    print("|---|---|---|---|---|---|---|")
    stats = {
        "quiet kept": 0,
        "quiet false reject": 0,
        "hogged dropped": 0,
        "hogged false keep": 0,
        "partial overlap": 0,
    }
    rows = []
    for r in runs:
        d = r["driver"]
        a, b = d["uptime_seconds_before"], d["uptime_seconds_after"]
        frac = overlap_fraction(a, b, windows)
        kept = (r["workload"], r["config"], r["fork"]) in kept_ids
        if frac >= 0.9:
            key = "hogged false keep" if kept else "hogged dropped"
        elif frac <= 0.1:
            key = "quiet false reject" if not kept else "quiet kept"
        else:
            key = "partial overlap"
        stats[key] += 1
        inv = r.get("invol_rate")
        rows.append((a, r["workload"], r["config"], r["fork"], frac, r["cpu_per_wall"],
                     inv, "kept" if kept else "dropped", key))
    for row in sorted(rows):
        _, w, c, f, frac, ratio, inv, verdict, key = row
        inv_text = f"{inv:,.0f}" if inv is not None else "n/a"
        print(f"| {w} | {c} | {f} | {frac:.0%} | {ratio:.3f} | {inv_text} | {verdict} ({key}) |")
    print()
    for k, v in stats.items():
        print(f"{k}: {v}")
    print()
    if stats["quiet false reject"] == 0 and stats["hogged false keep"] == 0:
        print("Filter produced zero false rejects and zero false keeps on this batch.")
    else:
        print("**Filter misclassified runs**; see rows marked false reject or false keep above.")


if __name__ == "__main__":
    main()
