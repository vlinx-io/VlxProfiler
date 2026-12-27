#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Filter a benchmark result batch down to runs unaffected by CPU contention and recompute overhead.

Why this pass is necessary: on a shared host, CPU preemption by unrelated processes is the
primary source of measurement contamination. Its effect is strictly one-directional -- it
can only slow the target process down, never speed it up -- so two complementary filters
can isolate clean runs.

**Method 1: CPU-seconds / wall-seconds ratio.** Ideally, a single-threaded compute workload
consumes ~1 CPU second per wall-clock second (ratio near 1.0). A ratio of 0.2 means the
process spent four-fifths of its time waiting for a CPU core, measuring the OS scheduler
rather than the profiler agent.

Pitfall encountered on the 2026-08-20 Linux batch: **never normalize across configurations.**
Originally, the reference ratio was the best run across all configurations of a workload,
which voided all 240 samples of `lock` + `full` (ratio 1.33 vs baseline 1.98). Yet 1.33 was
the exact behavior under test: enabling monitor contention profiling amplifies lock
contention, leaving threads blocked on monitors a third of the time. Comparing across
configurations misclassified genuine agent overhead as external CPU contention -- **the higher
the configuration's overhead, the more likely the entire cell was voided**.

The fix keeps the reference strictly **within the same cell** (same workload + same config):
all forks in a cell execute the exact same command and agent options, so ratio differences
within a cell can only come from host contention, never from the agent. The trade-off is
that an intra-cell threshold can never void an entire cell (the cell's best fork always
survives); Method 3 covers that blind spot.

**Method 2: Minimum iteration time.** External interference only slows iterations down, so
the fastest iteration across all forks experienced the least interference. Comparing
per-config minima provides a conservative, interference-resistant check.

**Method 3: Voluntary vs involuntary context-switch rates.** Used specifically to explain
why a cell's CPU/wall ratio is lower than baseline: involuntary switches happen when a
runnable thread is preempted (external CPU contention), whereas voluntary switches happen
when a thread blocks itself (lock or I/O waits). Method 3 only explains -- it never voids
runs (voiding remains Method 1's responsibility).

Empirical note: this context-switch signal is asymmetric. **It strongly rules out contention
when voluntary switches spike, but only weakly detects contention via involuntary switches.**
In testing, enabling monitor contention profiling on `lock` dropped the CPU/wall ratio to
70% of baseline while involuntary switches barely moved (1.3x) and voluntary switches jumped
4.3x -- clear self-blocking. Conversely, pinning four busy-spin hog processes onto a
single-threaded CPU workload dropped its ratio from 1.02 to 0.67 while involuntary switches
only rose from 230/s to 318/s (1.4x), comparable to normal intra-cell jitter, because long
CFS time slices make preempted threads wait longer per slice rather than switch much more
frequently. Therefore, rely on Method 1 to *detect* contention and Method 3 to *explain* it.

No single method suffices alone: Method 1 misses uniform batch-wide slowdown, Method 2
discards distribution shape, and Method 3 requires `/usr/bin/time` context-switch counters.
Trust conclusions only when all three align.

Usage:
    python3 vlx-bench/driver/clean_view.py vlx-bench/results/<batch_label>
"""

import json
import statistics
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from run_bench import bootstrap_ratio_ci, describe  # noqa: E402

# Runs whose CPU/wall ratio falls below this fraction of the **same cell's** best run
# are treated as CPU-contended and excluded from the clean subset.
CLEAN_RATIO_FLOOR = 0.95

# Trigger a cross-config diagnostic explanation when a cell's median CPU/wall ratio
# drops below this fraction of the same workload's baseline (diagnostic only, no voiding).
CROSS_CONFIG_ALERT = 0.95

# Display order for configurations. Keep baseline_b right next to baseline for easy A/A reading.
CONFIG_ORDER = ["baseline", "baseline_b", "sample", "sample_b", "sample_alloc", "full"]

# Minimum multiple over baseline context-switch rate to treat as a meaningful increase
# (normal intra-cell fork-to-fork jitter is ~10-20%).
CTX_RATIO_ALERT = 1.5


def load_runs(result_dir):
    runs = []
    for path in sorted((Path(result_dir) / "raw").glob("*.json")):
        payload = json.loads(path.read_text(encoding="utf-8"))
        driver = payload.get("driver", {})
        if "void_reason" in driver:
            continue
        if not payload.get("measured_nanos"):
            continue
        wall_ns = sum(payload["measured_nanos"])
        payload["cpu_per_wall"] = payload["process_cpu_nanos"] / wall_ns if wall_ns else 0.0
        # Context switches accumulate across the entire process lifetime (including startup
        # and warmup), so divide by total process wall time rather than measured-window time.
        proc_wall = driver.get("process_wall_seconds") or 0.0
        for key, field in (("invol_rate", "involuntary_ctx_switches"),
                           ("vol_rate", "voluntary_ctx_switches")):
            n = driver.get(field)
            payload[key] = (n / proc_wall) if (n is not None and proc_wall > 0) else None
        runs.append(payload)
    return runs


def cell_clean_set(cell_runs):
    """Select clean runs within a single cell: drop runs more than 5% below the cell's best ratio.

    The reference must stay intra-cell; cross-config normalization misclassifies agent-induced
    blocking as external contention (see module docstring).
    """
    best = max(r["cpu_per_wall"] for r in cell_runs)
    floor = best * CLEAN_RATIO_FLOOR
    return best, floor, [r for r in cell_runs if r["cpu_per_wall"] >= floor]


def median_or_none(values):
    vals = [v for v in values if v is not None]
    return statistics.median(vals) if vals else None


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    result_dir = Path(sys.argv[1])
    runs = load_runs(result_dir)
    if not runs:
        sys.exit(f"No usable benchmark runs found under {result_dir}")

    workloads = sorted({r["workload"] for r in runs})
    # Derive active configs from the data rather than hardcoding four configs, so A/A
    # noise-calibration batches (e.g. baseline + baseline_b only) render properly.
    present = {r["config"] for r in runs}
    configs = [c for c in CONFIG_ORDER if c in present]
    configs += sorted(present - set(configs))

    print(f"# Clean-Subset Analysis: {result_dir.name}")
    print()
    print(f"Criterion: any run whose CPU-s/wall-s falls below {CLEAN_RATIO_FLOOR:.0%} of the "
          f"**same cell's** (same workload + config) best run is treated as CPU-contended and excluded.")
    print("Intra-cell normalization is intentional: every fork in a cell runs identical agent "
          "flags, so intra-cell ratio drops reflect host contention rather than agent blocking.")
    print()

    for w in workloads:
        w_runs = [r for r in runs if r["workload"] == w]
        by_cfg_runs = {}
        for r in w_runs:
            by_cfg_runs.setdefault(r["config"], []).append(r)

        print(f"## Workload `{w}`")
        print()
        print("| Config | Runs | Best Cell CPU-s/Wall-s | Floor | Retained |")
        print("|---|---|---|---|---|")
        clean_by_cfg = {}
        for c in configs:
            cell = by_cfg_runs.get(c)
            if not cell:
                continue
            best, floor, clean = cell_clean_set(cell)
            clean_by_cfg[c] = clean
            print(f"| {c} | {len(cell)} | {best:.2f} | {floor:.2f} | {len(clean)} |")
        print()

        by_cfg = {}
        for c, clean in clean_by_cfg.items():
            by_cfg[c] = [n / 1e6 for r in clean for n in r["measured_nanos"]]
        all_by_cfg = {}
        for c, cell in by_cfg_runs.items():
            all_by_cfg[c] = [n / 1e6 for r in cell for n in r["measured_nanos"]]

        base = by_cfg.get("baseline", [])
        print("| Config | Clean Samples | Clean p50 (ms) | Clean Overhead | 95% CI | "
              "All-Run Min (ms) | Min-Based Overhead |")
        print("|---|---|---|---|---|---|---|")
        base_min = min(all_by_cfg["baseline"]) if all_by_cfg.get("baseline") else None
        for c in configs:
            vals = by_cfg.get(c, [])
            all_vals = all_by_cfg.get(c, [])
            if not all_vals:
                continue
            cmin = min(all_vals)
            min_over = (f"{(cmin / base_min - 1) * 100:+.2f}%"
                        if base_min and c != "baseline" else "baseline")
            if not vals:
                print(f"| {c} | 0 | -- | no clean runs | -- | {cmin:.1f} | {min_over} |")
                continue
            d = describe(vals)
            if c == "baseline" or not base:
                over, ci = "baseline", "--"
            else:
                point, lo, hi = bootstrap_ratio_ci(base, vals)
                over = f"{(point - 1) * 100:+.2f}%"
                ci = f"{(lo - 1) * 100:+.2f}% ~ {(hi - 1) * 100:+.2f}%"
            print(f"| {c} | {d['n']} | {d['p50']:.1f} | {over} | {ci} | "
                  f"{cmin:.1f} | {min_over} |")
        print()

        # Wide spread across surviving fork medians warns that remaining runs still saw drift.
        print("| Config | Clean Forks | Per-Fork Medians (ms) | Max/Min Ratio |")
        print("|---|---|---|---|")
        for c in configs:
            fork_meds = sorted(
                statistics.median(n / 1e6 for n in r["measured_nanos"])
                for r in clean_by_cfg.get(c, []))
            if not fork_meds:
                print(f"| {c} | 0 | no clean runs | -- |")
                continue
            ratio = fork_meds[-1] / fork_meds[0]
            print(f"| {c} | {len(fork_meds)} | "
                  f"{' / '.join(f'{m:.0f}' for m in fork_meds)} | {ratio:.2f}x |")
        print()

        report_cross_config(by_cfg_runs, configs)
        print()
        report_monotonicity(w, by_cfg, base)
        print()
        report_null_experiment(by_cfg, all_by_cfg)
        print()


def report_cross_config(by_cfg_runs, configs):
    """
    Cross-configuration comparison: identify cells whose CPU-s/wall-s dropped well below
    baseline and explain why.

    Diagnostic only (never voids runs). A low CPU-s/wall-s ratio has two distinct causes --
    external CPU preemption vs internal thread blocking -- that look identical from the ratio
    alone. Context switches separate them: preemption raises involuntary switches, whereas
    self-blocking raises voluntary switches (such as `lock` + `full` dropping to 67% of
    baseline due to amplified monitor contention).
    """
    base_runs = by_cfg_runs.get("baseline")
    if not base_runs:
        print("No baseline cell present; skipping cross-configuration comparison.")
        return
    base_ratio = statistics.median(r["cpu_per_wall"] for r in base_runs)
    base_inv = median_or_none([r["invol_rate"] for r in base_runs])
    base_vol = median_or_none([r["vol_rate"] for r in base_runs])

    print("Cross-configuration comparison (diagnostic only, no runs voided):")
    print()
    print("| Config | Median CPU-s/Wall-s | vs Baseline | Invol Ctx/s | Vol Ctx/s | Diagnosis |")
    print("|---|---|---|---|---|---|")
    for c in configs:
        cell = by_cfg_runs.get(c)
        if not cell:
            continue
        ratio = statistics.median(r["cpu_per_wall"] for r in cell)
        inv = median_or_none([r["invol_rate"] for r in cell])
        vol = median_or_none([r["vol_rate"] for r in cell])
        rel = ratio / base_ratio if base_ratio else 0.0
        inv_text = f"{inv:,.0f}" if inv is not None else "unrecorded"
        vol_text = f"{vol:,.0f}" if vol is not None else "unrecorded"
        if c == "baseline":
            verdict = "baseline"
        elif rel >= CROSS_CONFIG_ALERT:
            verdict = "on par with baseline; nothing to explain"
        elif inv is None or base_inv is None or not base_inv:
            verdict = ("lower than baseline, but context-switch counters are absent; "
                       "cannot distinguish CPU preemption from thread blocking")
        elif not base_vol:
            # On macOS, getrusage reports 0 voluntary context switches on multi-threaded JVMs,
            # leaving incomplete evidence that would mislead automated diagnosis.
            verdict = ("lower than baseline, but voluntary switches recorded as 0 (expected "
                       "from macOS getrusage on multi-threaded JVMs); inconclusive")
        else:
            inv_rel = inv / base_inv
            vol_rel = (vol / base_vol) if (vol is not None and base_vol) else None
            if inv_rel >= CTX_RATIO_ALERT:
                verdict = (f"involuntary switches rose to {inv_rel:.1f}x -- **possible CPU "
                           f"preemption** (or agent background threads competing for cores); "
                           f"treat this cell with caution and inspect manually")
            elif vol_rel is not None and vol_rel >= CTX_RATIO_ALERT:
                verdict = (f"involuntary switches stayed flat ({inv_rel:.1f}x) while voluntary "
                           f"switches rose to {vol_rel:.1f}x -- **threads blocked themselves** "
                           f"(genuine behavior under these agent options, not external noise)")
            else:
                verdict = (f"lower than baseline without a clear jump in either switch counter "
                           f"(involuntary {inv_rel:.1f}x); inspect manually")
        print(f"| {c} | {ratio:.2f} | {rel:.0%} | {inv_text} | {vol_text} | {verdict} |")
    print()
    print("Note: context-switch columns are reliable only on Linux. macOS `getrusage` reports "
          "0 voluntary switches for multi-threaded JVMs and inflates involuntary switch counts "
          "(2,798 in a 0.54 s pure compute loop); rely only on the ratio column on macOS.")
    print()
    print("Blind spot: if an external load slows the **entire batch** uniformly, baseline slows "
          "down alongside every other config and all relative ratios look normal. Always verify "
          "the pre/post host load average and top processes in `summary.json`.")


def report_null_experiment(by_cfg, all_by_cfg):
    """
    A/A null control: baseline and baseline_b run the exact same command, so their true
    difference is 0 by definition.

    Any measured deviation reflects the host's noise floor on this workload. Compared with
    monotonicity checks, A/A does not depend on three agent tiers, yields a number even when
    no inversion occurs, and produces a confidence interval.

    The noise floor is taken as the larger absolute endpoint of the 95% CI rather than the
    point estimate, because opposing jitter often cancels near 0 in the point estimate while
    the CI width reveals how far a real measurement can stray.
    """
    pairs = [(c, c + "_b") for c in ("baseline", "sample") if (c + "_b") in by_cfg]
    if not pairs:
        return
    print("A/A null control (both cells run identical commands):")
    for base_name, dup_name in pairs:
        a = by_cfg.get(base_name, [])
        b = by_cfg.get(dup_name, [])
        if not a or not b:
            continue
        point, lo, hi = bootstrap_ratio_ci(a, b)
        floor = max(abs(lo - 1), abs(hi - 1)) * 100
        print(f"  [{base_name} vs {dup_name}] clean subset {(point - 1) * 100:+.2f}%, "
              f"95% CI {(lo - 1) * 100:+.2f}% ~ {(hi - 1) * 100:+.2f}%")
        all_a = all_by_cfg.get(base_name, [])
        all_b = all_by_cfg.get(dup_name, [])
        if all_a and all_b:
            p2, lo2, hi2 = bootstrap_ratio_ci(all_a, all_b)
            floor = max(floor, max(abs(lo2 - 1), abs(hi2 - 1)) * 100)
            cv_a = statistics.pstdev(all_a) / statistics.mean(all_a) * 100
            cv_b = statistics.pstdev(all_b) / statistics.mean(all_b) * 100
            print(f"  [{base_name} vs {dup_name}] all runs {(p2 - 1) * 100:+.2f}%, "
                  f"95% CI {(lo2 - 1) * 100:+.2f}% ~ {(hi2 - 1) * 100:+.2f}%; "
                  f"CV {cv_a:.1f}% / {cv_b:.1f}%")
        print(f"  **[{base_name}] Noise floor: {floor:.2f} percentage points** "
              f"(max absolute 95% CI bound). Smaller effects cannot be resolved in this batch.")


def report_monotonicity(workload, by_cfg, base):
    """
    Monotonicity self-check: `full` is a superset of `sample_alloc`, which is a superset of
    `sample`, so overhead must be non-decreasing across tiers. Any inversion indicates that
    measurement noise still exceeds the incremental collector cost.
    """
    if not base:
        print("No clean baseline runs available; cannot evaluate monotonicity.")
        return
    order = ["sample", "sample_alloc", "full"]
    overheads = {}
    for c in order:
        vals = by_cfg.get(c)
        if vals:
            overheads[c] = (statistics.median(vals) / statistics.median(base) - 1) * 100

    violations = []
    present = [c for c in order if c in overheads]
    for earlier, later in zip(present, present[1:]):
        gap = overheads[earlier] - overheads[later]
        if gap > 0:
            violations.append((earlier, later, gap))

    if not violations:
        print("Monotonicity self-check: PASS (overhead is non-decreasing as collectors are added).")
        return
    worst = max(v[2] for v in violations)
    detail = "; ".join(
        f"{a} ({overheads[a]:+.2f}%) exceeds superset {b} ({overheads[b]:+.2f}%), "
        f"inverted by {gap:.2f} percentage points" for a, b, gap in violations)
    print(f"Monotonicity self-check: **FAIL**. {detail}.")
    print(f"Implied noise magnitude in this workload is at least {worst:.2f} percentage points; "
          f"smaller effects cannot be resolved in this batch.")


if __name__ == "__main__":
    main()
