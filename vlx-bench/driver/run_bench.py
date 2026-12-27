#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Driver script for the agent overhead benchmark suite.

It performs four tasks: calibrate the operation count per iteration, execute the
"workload x config x fork" matrix in randomized order, record pre- and post-run host
state, and aggregate the measured distributions with bootstrap confidence intervals.

Key design invariants required for trustworthy numbers:

1. **Calibrate once without the agent and share `ops` across all configurations.**
   Calibration runs in an uninstrumented JVM to determine how many operations constitute
   one iteration. Every configuration then performs the exact same amount of work. If each
   configuration calibrated itself, agent-enabled runs would automatically do fewer
   operations and hide their own overhead inside calibration.

2. **Fork multiple JVMs and warm up inside each fork.** JIT compilation decisions, GC heap
   ergonomics, and CPU/code-cache layout are process-level state; a distribution gathered
   from a single JVM process understates true variance.

3. **Randomly interleave configurations.** Host conditions drift over time (background
   daemons, thermal throttling, memory fragmentation). Running all `baseline` forks before
   all `sample` forks would dump drift onto a single configuration so it masquerades as
   agent overhead. Shuffling configurations per fork with a deterministic seed spreads
   drift evenly.

4. **Report full distributions rather than means.** A single outlier skews the mean.

5. **Compute bootstrap confidence intervals for median ratios.** Reporting "+1.3% slower"
   alone cannot separate signal from noise; if the 95% bootstrap interval crosses 0%, the
   batch cannot distinguish any difference.
"""

import argparse
import json
import os
import platform
import random
import re
import shlex
import shutil
import statistics
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
BENCH_DIR = HERE.parent
REPO_ROOT = BENCH_DIR.parent
CLASSES = BENCH_DIR / "build" / "classes"
# Java bytecode-instrumentation half of Probes, attached via -javaagent.
JAVA_AGENT_JAR = BENCH_DIR.parent / "dist" / "vlx-agent.jar"


def h2_jar():
    """Locate an H2 jar in the local Maven repository (required only by the jdbc workload).

    Not needed at compile time: JdbcWorkload compiles against java.sql and loads H2 at
    runtime via ServiceLoader.
    """
    candidates = sorted((Path.home() / ".m2" / "repository" / "com" / "h2database" / "h2")
                        .glob("*/h2-*.jar")) if (Path.home() / ".m2").exists() else []
    candidates = [c for c in candidates if "sources" not in c.name and "javadoc" not in c.name]
    return candidates[-1] if candidates else None


def classpath():
    """Build the target JVM classpath, appending H2 when present without affecting other workloads."""
    parts = [str(CLASSES)]
    jar = h2_jar()
    if jar:
        parts.append(str(jar))
    return os.pathsep.join(parts)

# ---------------------------------------------------------------------------
# Benchmark configurations. Option keys match vlx-agent-native/src/options.cpp.
# Note: `mode=sample` is invalid for pure sampling options; passing unknown keys
# causes the native agent to reject startup.
# ---------------------------------------------------------------------------
CONFIGS = {
    # Uninstrumented baseline denominator.
    "baseline": None,
    # Pure CPU sampling: signal sampler enabled, allocation/locks/Telemetries disabled.
    # Isolates net signal-interruption + stack-unwinding cost.
    "sample": "cpu=true,alloc=false,locks=false,telemetry=false,heap=false",
    # CPU + allocation sampling: adds JVMTI SampledObjectAlloc callbacks.
    "sample_alloc": "cpu=true,alloc=true,locks=false,telemetry=false,heap=false",
    # Full steady-state collectors: adds Monitor contention events and Telemetries polling.
    # Exit-time heap dump stays disabled because it measures shutdown pause, not throughput.
    "full": "cpu=true,alloc=true,locks=true,telemetry=true,heap=false",
    # A/A null controls identical to baseline / sample. Not included in default runs;
    # enable explicitly via --configs.
    #
    # Measures the host noise floor directly by running identical commands twice (expected
    # difference = 0) instead of inferring noise indirectly from monotonicity inversions.
    "baseline_b": None,
    # A/A null control with the sampling agent attached, capturing any extra variance
    # introduced by the signal sampler itself.
    "sample_b": "cpu=true,alloc=false,locks=false,telemetry=false,heap=false",
    # Probes: native side enables the probe event table while Java side instruments JDBC
    # using the default 32-frame stack depth.
    "probe": "cpu=true,alloc=false,locks=false,telemetry=false,heap=false,probes=true",
    # A/A null control for probe.
    "probe_b": "cpu=true,alloc=false,locks=false,telemetry=false,heap=false,probes=true",
    # External profiler agent for head-to-head comparison, configured via VLX_BENCH_OTHER_AGENT
    # (for example, JProfiler offline CPU sampling:
    #   -agentpath:/opt/jprofiler/bin/linux-x64/libjprofilerti.so=offline,id=1,config=/path/jprofiler_config.xml
    # ). Enabled explicitly via --configs to compare steady-state overhead side by side.
    "other": "OTHER",
}

# Configurations that also require attaching -javaagent and their corresponding option strings.
#
# Probes consist of two halves: native event recording (-agentpath ...probes=true) and
# Java bytecode instrumentation (-javaagent). Missing either half silences Probes completely
# and yields a misleading 0% overhead reading.
JAVA_AGENT_CONFIGS = {
    "probe": "probes=jdbc",
    "probe_b": "probes=jdbc",
}

# Default four configurations. A/A controls are excluded from routine runs to save runtime.
DEFAULT_CONFIGS = ["baseline", "sample", "sample_alloc", "full"]

NPROC = os.cpu_count() or 8

# Platform dispatch flags for Linux (/proc, GNU time, taskset) vs macOS (sysctl, vm_stat, BSD time).
IS_LINUX = sys.platform.startswith("linux")
IS_MACOS = sys.platform == "darwin"

# Native agent shared library filename for the active platform.
AGENT_LIB_NAME = "libvlxagent.so" if IS_LINUX else "libvlxagent.dylib"

# Contending thread count for the `lock` workload. Default is 2 based on empirical testing:
# 4 or 10 contending threads can double run-to-run variance within minutes because unfair
# monitor handoff makes results hypersensitive to OS thread preemption. Two threads sustain
# genuine lock saturation with ~10% dispersion; raise via --lock-threads on quiet hosts.
#
# Maximum tolerated excess of wall-clock elapsed time over monotonic time per run before
# declaring that the host went to sleep (2 s leaves headroom for process startup jitter;
# real system sleep jumps by tens of seconds or more).
SLEEP_TOLERANCE_SECONDS = 2.0

DEFAULT_LOCK_THREADS = 2
DEFAULT_THREAD_COUNT = 256


def build_workloads(lock_threads, thread_count):
    """Six single-dimension workloads (unlike mixed targets such as DemoApp)."""
    return {
        "cpu": {"align": 1, "extra": []},
        "alloc": {"align": 1, "extra": []},
        "io": {"align": 1, "extra": []},
        "lock": {"align": lock_threads, "extra": [f"--lock-threads={lock_threads}"]},
        "threads": {"align": thread_count, "extra": [f"--thread-count={thread_count}"]},
        "jdbc": {"align": 1, "extra": []},
    }


WORKLOAD_NAMES = ["cpu", "alloc", "io", "lock", "threads", "jdbc"]

# Preset execution profiles: `smoke` verifies end-to-end plumbing; `full` produces report numbers.
PROFILES = {
    "smoke": {"forks": 3, "warmup": 8, "measure": 12, "target_ms": 350},
    "full": {"forks": 8, "warmup": 15, "measure": 30, "target_ms": 400},
}


# ---------------------------------------------------------------------------
# Histograms: decode logarithmic buckets written by io.vlx.bench.Histogram.
# ---------------------------------------------------------------------------

def bucket_lower_bound(index: int, sub_bits: int) -> float:
    """Recover the inclusive lower bound of a bucket index (inverse of Histogram.bucketOf)."""
    sub_count = 1 << sub_bits
    if index < sub_count:
        return float(index)
    k = index >> sub_bits
    sub = index & (sub_count - 1)
    exponent = k + sub_bits - 1
    return float((1 << exponent) + sub * (1 << (exponent - sub_bits)))


def merge_histograms(hists):
    """Merge multiple histograms after verifying matching sub_bits precision."""
    merged = {"sub_bits": None, "count": 0, "min": None, "max": None, "buckets": {}}
    for h in hists:
        if h is None:
            continue
        if merged["sub_bits"] is None:
            merged["sub_bits"] = h["sub_bits"]
        elif merged["sub_bits"] != h["sub_bits"]:
            raise ValueError("Cannot merge histograms with mismatched sub_bits precision")
        merged["count"] += h["count"]
        if h["count"] > 0:
            merged["min"] = h["min"] if merged["min"] is None else min(merged["min"], h["min"])
            merged["max"] = h["max"] if merged["max"] is None else max(merged["max"], h["max"])
        for k, v in h["buckets"].items():
            merged["buckets"][k] = merged["buckets"].get(k, 0) + v
    return merged


def histogram_percentiles(hist, quantiles=(0.5, 0.9, 0.99)):
    """Extract quantiles from a merged histogram using each bucket's conservative lower bound."""
    if hist is None or hist["count"] == 0:
        return {}
    sub_bits = hist["sub_bits"]
    items = sorted(((int(k), v) for k, v in hist["buckets"].items()))
    total = hist["count"]
    out = {"count": total, "min": hist["min"], "max": hist["max"]}
    targets = [(q, q * total) for q in quantiles]
    seen = 0
    ti = 0
    for index, count in items:
        seen += count
        while ti < len(targets) and seen >= targets[ti][1]:
            out[f"p{int(targets[ti][0] * 100)}"] = bucket_lower_bound(index, sub_bits)
            ti += 1
        if ti >= len(targets):
            break
    while ti < len(targets):
        out[f"p{int(targets[ti][0] * 100)}"] = float(hist["max"])
        ti += 1
    return out


# ---------------------------------------------------------------------------
# Distribution statistics
# ---------------------------------------------------------------------------

def percentile(sorted_values, q):
    """Linearly interpolated quantile (steadier than nearest-rank on small sample counts)."""
    if not sorted_values:
        return None
    if len(sorted_values) == 1:
        return float(sorted_values[0])
    pos = q * (len(sorted_values) - 1)
    lo = int(pos)
    hi = min(lo + 1, len(sorted_values) - 1)
    frac = pos - lo
    return sorted_values[lo] * (1 - frac) + sorted_values[hi] * frac


def describe(values):
    s = sorted(values)
    return {
        "n": len(s),
        "min": s[0],
        "p50": percentile(s, 0.5),
        "p90": percentile(s, 0.9),
        "p99": percentile(s, 0.99),
        "max": s[-1],
        "mean": statistics.fmean(s),
        "stdev": statistics.stdev(s) if len(s) > 1 else 0.0,
    }


def bootstrap_ratio_ci(sample_a, sample_b, iterations=2000, seed=20260818):
    """
    Compute a 95% bootstrap confidence interval for the ratio of medians.

    Returns (point_estimate, p2_5, p97_5) where ratio = median(b) / median(a).
    Pass baseline iteration times as `sample_a` and candidate times as `sample_b`:
    ratios > 1.0 indicate slowdown, and an interval spanning 1.0 is statistically
    indistinguishable from noise.
    """
    rng = random.Random(seed)
    n_a, n_b = len(sample_a), len(sample_b)
    if n_a == 0 or n_b == 0:
        return None, None, None
    point = statistics.median(sample_b) / statistics.median(sample_a)
    ratios = []
    for _ in range(iterations):
        ra = statistics.median([sample_a[rng.randrange(n_a)] for _ in range(n_a)])
        rb = statistics.median([sample_b[rng.randrange(n_b)] for _ in range(n_b)])
        ratios.append(rb / ra)
    ratios.sort()
    return point, percentile(ratios, 0.025), percentile(ratios, 0.975)


# ---------------------------------------------------------------------------
# Host machine state
# ---------------------------------------------------------------------------

def shell(cmd, timeout=20):
    """Run a shell command and return stripped stdout.

    20 s suffices for host queries; callers running jstack or gdb on hung processes
    pass a larger timeout so stack capture is not truncated prematurely.
    """
    try:
        return subprocess.run(cmd, shell=True, capture_output=True, text=True,
                              timeout=timeout).stdout.strip()
    except Exception as exc:  # noqa: BLE001
        return f"(unavailable: {exc})"


def load_average():
    try:
        return list(os.getloadavg())
    except OSError:
        return None


def read_text(path):
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as fh:
            return fh.read()
    except OSError:
        return ""


def free_memory_bytes():
    """Estimate available physical memory using each platform's native accounting."""
    if IS_LINUX:
        # MemAvailable estimates reclaimable memory without swapping, unlike MemFree
        # which stays small because Linux uses spare RAM for page cache.
        m = re.search(r"^MemAvailable:\s+(\d+) kB", read_text("/proc/meminfo"), re.M)
        return int(m.group(1)) * 1024 if m else 0
    # Sum free, inactive, and speculative pages from vm_stat on macOS.
    text = shell("vm_stat")
    m = re.search(r"page size of (\d+) bytes", text)
    page = int(m.group(1)) if m else 4096
    def pages(label):
        mm = re.search(rf"{label}:\s+(\d+)", text)
        return int(mm.group(1)) if mm else 0
    return (pages("Pages free") + pages("Pages inactive") + pages("Pages speculative")) * page


def boot_time_epoch():
    """Return host boot timestamp in epoch seconds (must stay constant across a valid batch)."""
    if IS_LINUX:
        m = re.search(r"^btime (\d+)", read_text("/proc/stat"), re.M)
        return int(m.group(1)) if m else None
    text = shell("sysctl -n kern.boottime")
    m = re.search(r"sec\s*=\s*(\d+)", text)
    return int(m.group(1)) if m else None


def top_processes():
    """Top CPU-consuming processes, recorded to diagnose external contention post-hoc."""
    if IS_LINUX:
        # procps rejects BSD `-r`; use `--sort=-%cpu` instead.
        return shell("ps -A -o %cpu,comm --sort=-%cpu | head -12")
    return shell("ps -A -o %cpu,comm -r | head -12")


def thermal_state():
    """Query thermal / throttling sensors, explicitly noting when sensors are unavailable."""
    if IS_LINUX:
        zones = sorted(Path("/sys/class/thermal").glob("thermal_zone*"))
        if not zones:
            return ("No /sys/class/thermal/thermal_zone* entries found (typical inside VMs, "
                    "where thermal state and throttling are managed by the hypervisor).")
        out = []
        for z in zones:
            typ = read_text(z / "type").strip()
            raw = read_text(z / "temp").strip()
            try:
                out.append(f"{z.name}({typ}): {int(raw) / 1000:.1f}C")
            except ValueError:
                out.append(f"{z.name}({typ}): {raw}")
        return "; ".join(out)
    return shell("pmset -g therm 2>/dev/null | head -20")


def cpu_scaling_state():
    """Report CPU frequency-scaling driver and governor state for benchmark reproducibility."""
    if not IS_LINUX:
        return "macOS exposes no public CPU frequency-governor interface."
    cpufreq = Path("/sys/devices/system/cpu/cpu0/cpufreq")
    if not cpufreq.is_dir():
        return ("No cpufreq driver active (/sys/devices/system/cpu/cpu0/cpufreq absent); "
                "typical inside VMs where CPU frequency is controlled by the hypervisor.")
    govs = []
    for g in sorted(Path("/sys/devices/system/cpu").glob("cpu*/cpufreq/scaling_governor")):
        govs.append(f"{g.parent.parent.name}={read_text(g).strip()}")
    driver = read_text(cpufreq / "scaling_driver").strip()
    return f"driver={driver} governors: {' '.join(govs)}"


def machine_snapshot(tag):
    return {
        "tag": tag,
        "time": datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
        "load_average": load_average(),
        "free_memory_bytes": free_memory_bytes(),
        "uptime_raw": shell("uptime"),
        "uptime_seconds": (time.time() - boot_time_epoch()) if boot_time_epoch() else None,
        "boot_time_epoch": boot_time_epoch(),
        "thermal": thermal_state(),
        "top_processes": top_processes(),
    }


def machine_info():
    if IS_LINUX:
        cpuinfo = read_text("/proc/cpuinfo")
        brand = re.search(r"^model name\s*:\s*(.+)$", cpuinfo, re.M)
        memtotal = re.search(r"^MemTotal:\s+(\d+) kB", read_text("/proc/meminfo"), re.M)
        pretty = re.search(r'^PRETTY_NAME="?([^"\n]+)"?', read_text("/etc/os-release"), re.M)
        # Use locale-independent systemd-detect-virt rather than parsing `lscpu` output.
        hypervisor = shell("systemd-detect-virt 2>/dev/null || true")
        if hypervisor in ("", "none"):
            hypervisor = "(none detected; appears to be bare metal)"
        return {
            "platform": platform.platform(),
            "machine": platform.machine(),
            "cpu_brand": brand.group(1).strip() if brand else "(unreadable)",
            "logical_cpus": NPROC,
            "performance_cores": "",
            "efficiency_cores": "",
            "memory_bytes": int(memtotal.group(1)) * 1024 if memtotal else 0,
            "os_version": pretty.group(1) if pretty else "",
            "os_build": platform.release(),
            "uptime": shell("uptime"),
            "cpu_scaling": cpu_scaling_state(),
            "hypervisor": hypervisor,
            "kernel_cmdline": read_text("/proc/cmdline").strip(),
        }
    return {
        "platform": platform.platform(),
        "machine": platform.machine(),
        "cpu_brand": shell("sysctl -n machdep.cpu.brand_string"),
        "logical_cpus": NPROC,
        "performance_cores": shell("sysctl -n hw.perflevel0.logicalcpu"),
        "efficiency_cores": shell("sysctl -n hw.perflevel1.logicalcpu"),
        "memory_bytes": int(shell("sysctl -n hw.memsize") or 0),
        "os_version": shell("sw_vers -productVersion"),
        "os_build": shell("sw_vers -buildVersion"),
        "uptime": shell("uptime"),
        "cpu_scaling": cpu_scaling_state(),
    }


# ---------------------------------------------------------------------------
# Single-fork execution
# ---------------------------------------------------------------------------

def java_binary(java_home):
    if java_home:
        return str(Path(java_home) / "bin" / "java")
    if os.environ.get("JAVA_HOME"):
        return str(Path(os.environ["JAVA_HOME"]) / "bin" / "java")
    found = shutil.which("java")
    if not found:
        sys.exit("java binary not found; set JAVA_HOME")
    return found


def time_wrapper():
    """
    Return `([wrapper_argv], parse_max_rss_bytes_fn)` for `/usr/bin/time`.

    macOS ships BSD time (`-l`, RSS in bytes), while Linux ships GNU time (`-v`, RSS in KB;
    passing `-l` fails immediately with non-zero exit).
    """
    if not Path("/usr/bin/time").exists():
        return [], lambda _stderr: None
    if IS_LINUX:
        def parse(stderr):
            m = re.search(r"Maximum resident set size \(kbytes\):\s+(\d+)", stderr or "")
            return int(m.group(1)) * 1024 if m else None
        return ["/usr/bin/time", "-v"], parse

    def parse(stderr):
        m = re.search(r"(\d+)\s+maximum resident set size", stderr or "")
        return int(m.group(1)) if m else None
    return ["/usr/bin/time", "-l"], parse


TIME_PREFIX, PARSE_MAX_RSS = time_wrapper()


def parse_context_switches(stderr):
    """
    Parse `(voluntary_switches, involuntary_switches)` from `/usr/bin/time` stderr.

    Distinguishes two causes of a low CPU-s/wall-s ratio:
    - **External CPU preemption**: runnable threads preempted by the scheduler (involuntary).
    - **Internal blocking**: threads waiting on monitors, I/O, or signals (voluntary), such as
      amplified lock contention under Monitor profiling.
    """
    text = stderr or ""
    if IS_LINUX:
        vol = re.search(r"Voluntary context switches:\s+(\d+)", text)
        inv = re.search(r"Involuntary context switches:\s+(\d+)", text)
    else:
        vol = re.search(r"(\d+)\s+voluntary context switches", text)
        inv = re.search(r"(\d+)\s+involuntary context switches", text)
    return (int(vol.group(1)) if vol else None,
            int(inv.group(1)) if inv else None)


def agent_args(agent_lib, config_name, snapshot_path):
    """Build JVM agent arguments for `config_name`, or an empty list for baseline."""
    opts = CONFIGS[config_name]
    if opts is None:
        return []
    if opts == "OTHER":
        return shlex.split(os.environ["VLX_BENCH_OTHER_AGENT"])
    # `log=warn` suppresses routine startup banners on stderr; `output=` is required
    # because the agent refuses to start without either a file destination or a server.
    args = [f"-agentpath:{agent_lib}={opts},output={snapshot_path},log=warn"]
    probe_opts = JAVA_AGENT_CONFIGS.get(config_name)
    if probe_opts:
        args.append(f"-javaagent:{JAVA_AGENT_JAR}={probe_opts}")
    return args


# Negative Popen return codes indicate termination by signal.
FATAL_SIGNALS = {
    4: "SIGILL (illegal instruction)",
    6: "SIGABRT (JVM abort, typically a fatal internal error)",
    9: "SIGKILL (force-killed, typically OOM killer)",
    11: "SIGSEGV (segmentation fault)",
    27: "SIGPROF (profiling timer signal)",
}


def describe_exit(returncode, stderr):
    """Format a human-readable explanation for a non-zero JVM exit status."""
    tail = "\n".join((stderr or "").strip().splitlines()[-6:])
    if returncode < 0:
        signo = -returncode
        name = FATAL_SIGNALS.get(signo, f"signal {signo}")
        extra = ""
        if signo == 27:
            extra = ("; SIGPROF is the signal used by the agent's signal sampler -- "
                     "termination by SIGPROF indicates a thread received it while no "
                     "handler was installed, triggering the default terminate action")
        return (f"Process killed by {name} (exit code {returncode}){extra}. "
                f"Last stderr lines: {tail}")
    return f"Process exited with code {returncode}. Last stderr lines: {tail}"


def child_pids(pid):
    """List direct child PIDs of `pid` (used to locate the inner java process on timeout)."""
    out = shell(f"pgrep -P {pid}")
    return [int(x) for x in out.split() if x.strip().isdigit()]


def find_java_pid(root_pid, java_binary_path):
    """Walk down wrapper layers (`taskset -> /usr/bin/time -> java`) to find the java PID."""
    name = Path(java_binary_path).name
    frontier = [root_pid]
    for _ in range(4):
        nxt = []
        for p in frontier:
            comm = shell(f"ps -p {p} -o comm=")
            if comm.strip().endswith(name):
                return p
            nxt.extend(child_pids(p))
        if not nxt:
            return None
        frontier = nxt
    return None


def process_cpu_seconds(pid):
    """Return cumulative CPU seconds consumed by `pid`, or None if unavailable.

    Sampling twice 2 s apart during timeout handling separates a genuine deadlock (0 CPU
    progress) from severe CPU starvation (CPU time still advancing).
    """
    if IS_LINUX:
        stat = read_text(f"/proc/{pid}/stat")
        fields = stat.rsplit(") ", 1)[-1].split() if ")" in stat else []
        if len(fields) <= 12:
            return None
        hz = os.sysconf("SC_CLK_TCK") or 100
        return (int(fields[11]) + int(fields[12])) / hz
    raw = shell(f"ps -p {pid} -o time=").strip()
    if not raw:
        return None
    days = 0
    if "-" in raw:
        d, raw = raw.split("-", 1)
        days = int(d)
    parts = raw.split(":")
    try:
        nums = [float(x) for x in parts]
    except ValueError:
        return None
    seconds = 0.0
    for n in nums:
        seconds = seconds * 60 + n
    return seconds + days * 86400


def capture_full_dossier(root_pid, java):
    """Invoke tools/capture_hang.py to save an untruncated hang dossier to disk.

    Complements `capture_hang_evidence` (which stores a 600-line summary in JSON metadata)
    with full per-thread kernel stacks and VM safepoint diagnostics. Failures return None
    so hang collection never disrupts the rest of the benchmark batch.
    """
    script = Path(__file__).resolve().parents[2] / "tools" / "capture_hang.py"
    if not script.exists():
        return None
    jpid = find_java_pid(root_pid, java)
    if jpid is None:
        return None
    outdir = (Path.home() / "Temp" / "vlx-hang"
              / f"bench_hang_{time.strftime('%Y%m%d_%H%M')}_pid{jpid}")
    try:
        subprocess.run([sys.executable, str(script), "--pid", str(jpid),
                        "--outdir", str(outdir)],
                       capture_output=True, timeout=300)
    except (OSError, subprocess.TimeoutExpired):
        return None
    return outdir if (outdir / "summary.md").exists() else None


def capture_hang_evidence(root_pid, java, out_json, verdict, timeout_dump=60):
    """
    Capture diagnostic evidence from a timed-out benchmark process before killing it:
      1. Whether the result JSON was already written (written = hung during JVM shutdown;
         absent = hung before `measure()` finished).
      2. Load average, 2-second CPU-time delta, and per-thread `/proc` kernel state.
      3. Java thread dump (`jstack`) and native backtraces (`gdb`).
    """
    verdict.clear()
    lines = [f"Result JSON {'already written' if Path(out_json).exists() else 'not yet written'}",
             f"Current load average: {load_average()}"]
    jpid = find_java_pid(root_pid, java)
    if jpid is None:
        lines.append(f"Java process not found under root pid {root_pid} (may have already exited)")
        return "\n".join(lines)
    lines.append(f"java pid = {jpid}")

    cpu_a = process_cpu_seconds(jpid)
    time.sleep(2)
    cpu_b = process_cpu_seconds(jpid)
    if cpu_a is not None and cpu_b is not None:
        delta = cpu_b - cpu_a
        verdict["cpu_delta_seconds"] = delta
        lines.append(f"CPU consumed over 2 s probe window: {delta:.2f} s "
                     f"(~0 = genuinely hung; >0 = still executing under heavy contention)")

    if IS_LINUX:
        task_dir = Path(f"/proc/{jpid}/task")
        states = []
        try:
            for t in sorted(task_dir.iterdir()):
                stat = read_text(t / "stat")
                comm = read_text(t / "comm").strip()
                fields = stat.rsplit(") ", 1)[-1].split() if ")" in stat else []
                st = fields[0] if fields else "?"
                utime = fields[11] if len(fields) > 11 else "?"
                stime = fields[12] if len(fields) > 12 else "?"
                wchan = read_text(t / "wchan").strip()
                states.append(f"  {t.name} {comm} state={st} utime={utime} stime={stime} "
                              f"wchan={wchan}")
        except OSError as exc:  # noqa: BLE001
            states.append(f"  (failed to read /proc: {exc})")
        lines.append(f"Threads ({len(states)} total):")
        lines.extend(states)

    jstack = Path(java).parent / "jstack"
    if jstack.exists():
        dump = shell(f"timeout {timeout_dump} {jstack} -l {jpid} 2>&1 | head -400",
                     timeout=timeout_dump + 10)
        lines.append("jstack output:\n" + (dump or "(empty)"))
    else:
        lines.append(f"{jstack} not found; skipping Java thread dump")

    # jstack relies on JVM Dynamic Attach, which times out when the VM is frozen at a
    # safepoint or internal lock; gdb captures native thread stacks regardless.
    if shutil.which("gdb"):
        native = shell(
            f"timeout {timeout_dump * 2} sudo -n gdb -p {jpid} -batch "
            f"-ex 'set pagination off' -ex 'thread apply all bt' 2>&1 | head -600",
            timeout=timeout_dump * 2 + 10)
        lines.append("gdb native backtraces:\n"
                     + (native or "(empty; passwordless sudo unavailable or ptrace restricted)"))
    else:
        lines.append("gdb not installed; native thread stacks unavailable.")
    return "\n".join(lines)


def run_one(java, agent_lib, workload, config, fork, ops, warmup, measure,
            out_json, scratch, extra_args, timeout, cpu_list=None):
    """
    Launch one JVM fork and return driver-side metadata.

    On timeout, capture hang diagnostics first (recording strictly observed facts rather
    than hardcoded guesses), kill the entire process group, and void the run so hung
    timings never pollute aggregated distributions.
    """
    snapshot = scratch / f"{workload}-{config}-{fork}.vlxsnap"
    cmd = (["taskset", "-c", cpu_list] if cpu_list else []) + TIME_PREFIX + [java]
    cmd += agent_args(agent_lib, config, snapshot)
    cmd += [
        "-cp", classpath(), "io.vlx.bench.Bench",
        f"--workload={workload}",
        f"--ops={ops}",
        f"--warmup={warmup}",
        f"--measure={measure}",
        f"--config={config}",
        f"--fork={fork}",
        f"--out={out_json}",
        f"--scratch-dir={scratch}",
    ] + extra_args

    load_before = load_average()
    # Compare wall clock against monotonic clock to detect host sleep mid-run.
    started = time.time()
    mono_started = time.monotonic()
    boot_before = boot_time_epoch()
    uptime_before = (time.time() - boot_before) if boot_before else None
    timed_out = False
    hang_evidence = None
    hang_verdict = {}
    # Place wrapper and java into a dedicated session/process group so killpg reaps everything.
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            text=True, start_new_session=True)
    try:
        stdout, stderr = proc.communicate(timeout=timeout)
    except subprocess.TimeoutExpired:
        timed_out = True
        try:
            hang_evidence = capture_hang_evidence(proc.pid, java, out_json, hang_verdict)
        except Exception as exc:  # noqa: BLE001
            hang_evidence = f"(hang evidence capture failed: {exc})"
        dossier = capture_full_dossier(proc.pid, java)
        if dossier:
            hang_evidence += f"\n\nFull hang dossier saved to {dossier}"
        try:
            os.killpg(os.getpgid(proc.pid), 9)
        except ProcessLookupError:
            pass
        stdout, stderr = proc.communicate()
    wall = time.time() - started
    mono = time.monotonic() - mono_started
    slept_seconds = max(0.0, wall - mono)
    boot_after = boot_time_epoch()
    uptime_after = (time.time() - boot_after) if boot_after else None
    uptime_delta = ((uptime_after - uptime_before)
                    if (uptime_after is not None and uptime_before is not None) else None)

    # Never abort the whole batch when a single cell crashes: void this run, record exit code
    # and stderr tail, and continue -- a crash is a finding for the report, not a reason to lose
    # half an hour of surrounding measurements.
    crash_reason = None
    if not timed_out and proc.returncode != 0:
        crash_reason = describe_exit(proc.returncode, stderr)

    rss = PARSE_MAX_RSS(stderr)
    vol_switches, invol_switches = parse_context_switches(stderr)

    snapshot_bytes = snapshot.stat().st_size if snapshot.exists() else 0
    if snapshot.exists():
        snapshot.unlink()

    meta = {
        "command": " ".join(cmd),
        "process_wall_seconds": wall,
        "process_monotonic_seconds": mono,
        "slept_seconds": slept_seconds,
        "uptime_seconds_before": uptime_before,
        "uptime_seconds_after": uptime_after,
        "uptime_delta_seconds": uptime_delta,
        "boot_time_epoch_before": boot_before,
        "boot_time_epoch_after": boot_after,
        "load_average_before": load_before,
        "max_rss_bytes": rss,
        "snapshot_bytes": snapshot_bytes,
        "timed_out": timed_out,
        # Recorded to separate external CPU preemption from self-blocking; see parse_context_switches.
        "voluntary_ctx_switches": vol_switches,
        "involuntary_ctx_switches": invol_switches,
    }
    if crash_reason:
        meta["exit_code"] = proc.returncode
        meta["void_reason"] = crash_reason
    elif boot_before is not None and boot_after is not None and boot_before != boot_after:
        meta["void_reason"] = (
            f"Host rebooted mid-run (boot epoch changed from {boot_before} to {boot_after}); "
            "run voided.")
    elif uptime_delta is not None and uptime_delta - mono > SLEEP_TOLERANCE_SECONDS:
        meta["void_reason"] = (
            f"System uptime advanced by {uptime_delta:.0f} s while monotonic clock advanced "
            f"only {mono:.0f} s ({uptime_delta - mono:.0f} s spent asleep); run voided.")
    elif slept_seconds > SLEEP_TOLERANCE_SECONDS:
        meta["void_reason"] = (
            f"Host slept ~{slept_seconds:.0f} s during this run (wall clock {wall:.0f} s vs "
            f"monotonic {mono:.0f} s), invalidating wall/CPU timing; run voided.")
    if timed_out:
        wrote_json = Path(out_json).exists()
        where = ("measurement completed and result JSON was written; hung during JVM shutdown"
                 if wrote_json else
                 "result JSON was never written; hung before measurement loop completed")
        delta = hang_verdict.get("cpu_delta_seconds")
        if delta is None:
            how = "CPU progress could not be sampled; unable to distinguish hang from starvation"
        elif delta < 0.2:
            how = (f"consumed only {delta:.2f} s CPU over 2 s -- **genuinely hung** "
                   f"(inspect captured thread stacks)")
        else:
            how = (f"consumed {delta:.2f} s CPU over 2 s -- **still running under heavy "
                   f"contention** (timeout too tight for current host load, not a deadlock)")
        meta["void_reason"] = (
            f"Process did not exit within {timeout:.0f} s and was force-killed ({where}; {how}). "
            f"Run voided and excluded from summary.")
        meta["wrote_result_json"] = wrote_json
        meta["stderr_tail"] = "\n".join((stderr or "").strip().splitlines()[-20:])
        meta["stdout_tail"] = "\n".join((stdout or "").strip().splitlines()[-20:])
        if hang_evidence:
            meta["hang_evidence"] = hang_evidence
    return meta


# ---------------------------------------------------------------------------
# Main workflow
# ---------------------------------------------------------------------------

def calibrate(java, workload, target_ms, scratch, extra_args, align, cpu_list=None):
    """Calibrate `ops` per iteration in an uninstrumented JVM pinned to the same CPU set."""
    cmd = (["taskset", "-c", cpu_list] if cpu_list else []) + \
          [java, "-cp", classpath(), "io.vlx.bench.Bench",
           f"--workload={workload}", "--calibrate",
           f"--target-ms={target_ms}", f"--align={align}",
           f"--scratch-dir={scratch}"] + extra_args
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=600)
    if proc.returncode != 0:
        raise RuntimeError(f"Calibration failed: {' '.join(cmd)}\n{proc.stderr}")
    return int(proc.stdout.strip().splitlines()[-1]), " ".join(cmd)


def main():
    ap = argparse.ArgumentParser(description="vlx-profiler agent overhead benchmark suite")
    ap.add_argument("--profile", choices=sorted(PROFILES), default="smoke")
    ap.add_argument("--workloads", default=",".join(WORKLOAD_NAMES))
    ap.add_argument("--configs", default=",".join(DEFAULT_CONFIGS))
    ap.add_argument("--forks", type=int, default=None)
    ap.add_argument("--warmup", type=int, default=None)
    ap.add_argument("--measure", type=int, default=None)
    ap.add_argument("--target-ms", type=int, default=None)
    ap.add_argument("--java-home", default=os.environ.get("JAVA_HOME"))
    ap.add_argument("--agent", default=str(REPO_ROOT / "dist" / AGENT_LIB_NAME))
    ap.add_argument("--cpu-list", default=None,
                    help="Pin calibration and benchmark JVMs to this CPU list (taskset -c syntax, "
                         "e.g. 4-7; Linux only).")
    ap.add_argument("--out-dir", default=str(BENCH_DIR / "results"))
    ap.add_argument("--label", default=None, help="Batch result directory name (defaults to timestamp)")
    ap.add_argument("--timeout", type=int, default=1800)
    ap.add_argument("--lock-threads", type=int, default=DEFAULT_LOCK_THREADS,
                    help=f"Contending thread count for lock workload (default: {DEFAULT_LOCK_THREADS})")
    ap.add_argument("--thread-count", type=int, default=DEFAULT_THREAD_COUNT,
                    help=f"Worker thread count for threads workload (default: {DEFAULT_THREAD_COUNT})")
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()

    workloads_spec = build_workloads(args.lock_threads, args.thread_count)
    profile = PROFILES[args.profile]
    forks = args.forks or profile["forks"]
    warmup = args.warmup or profile["warmup"]
    measure = args.measure or profile["measure"]
    target_ms = args.target_ms or profile["target_ms"]

    workloads = [w.strip() for w in args.workloads.split(",") if w.strip()]
    configs = [c.strip() for c in args.configs.split(",") if c.strip()]
    for w in workloads:
        if w not in workloads_spec:
            sys.exit(f"Unknown workload: {w}")
    for c in configs:
        if c not in CONFIGS:
            sys.exit(f"Unknown config: {c}")

    if not CLASSES.exists():
        sys.exit(f"Benchmark classes not compiled; run {BENCH_DIR / 'build.sh'} first")
    agent_lib = Path(args.agent)
    if any(CONFIGS[c] not in (None, "OTHER") for c in configs) and not agent_lib.exists():
        sys.exit(f"Native agent library not found: {agent_lib} (run ./build.sh native in repo root)")
    if "other" in configs and not os.environ.get("VLX_BENCH_OTHER_AGENT"):
        sys.exit("Config 'other' requires VLX_BENCH_OTHER_AGENT to contain full JVM agent flags, "
                 "e.g. -agentpath:/opt/jprofiler/bin/linux-x64/libjprofilerti.so=offline,id=1,config=...")
    if any(c in JAVA_AGENT_CONFIGS for c in configs) and not JAVA_AGENT_JAR.exists():
        sys.exit(f"Java probe agent jar not found: {JAVA_AGENT_JAR} (run ./build.sh java in repo root)")
    if "jdbc" in workloads and h2_jar() is None:
        sys.exit("H2 jar not found in local Maven repository; fetch H2 first or omit jdbc from --workloads.")

    java = java_binary(args.java_home)
    label = args.label or datetime.now().strftime("%Y%m%d_%H%M")
    out_dir = Path(args.out_dir) / label
    raw_dir = out_dir / "raw"
    raw_dir.mkdir(parents=True, exist_ok=True)
    scratch = out_dir / "scratch"
    scratch.mkdir(parents=True, exist_ok=True)

    total_cells = len(workloads) * len(configs) * forks
    est_seconds = total_cells * (warmup + measure) * target_ms / 1000.0 + total_cells * 1.5
    print(f"Batch {label}: {len(workloads)} workloads x {len(configs)} configs x {forks} forks "
          f"= {total_cells} runs")
    print(f"Per run: {warmup} warmup + {measure} measured iterations (~{target_ms} ms/iteration)")
    print(f"Estimated duration: ~{est_seconds / 60:.0f} min\n")

    if args.dry_run:
        for w in workloads:
            for c in configs:
                print(f"  {w:8s} {c}")
        return 0

    if args.cpu_list and not shutil.which("taskset"):
        sys.exit("taskset is unavailable on this host (unsupported on macOS); "
                 "omit --cpu-list and note unpinned CPUs in the report.")

    machine = {
        "info": machine_info(),
        "cpu_list": args.cpu_list or "(unpinned; OS scheduler may place threads on any CPU)",
        "before": machine_snapshot("before"),
        "java": shell(f"{java} -version 2>&1"),
        "agent_library": str(agent_lib),
        "agent_library_mtime": (
            datetime.fromtimestamp(agent_lib.stat().st_mtime).strftime("%Y-%m-%d %H:%M:%S")
            if agent_lib.exists() else None),
        "git_commit": shell(f"git -C {REPO_ROOT} rev-parse --short HEAD"),
    }

    print("Calibrating operations per iteration (without agent)...")
    ops_map = {}
    calib_cmds = {}
    for w in workloads:
        ops, cmd = calibrate(java, w, target_ms, scratch,
                             workloads_spec[w]["extra"], workloads_spec[w]["align"],
                             args.cpu_list)
        ops_map[w] = ops
        calib_cmds[w] = cmd
        print(f"  {w:8s} ops/iteration = {ops:,}")
    print()

    expected = (warmup + measure) * target_ms / 1000.0
    per_run_timeout = min(args.timeout, max(60.0, expected * 3 + 60))
    print(f"Per-run timeout set to {per_run_timeout:.0f} s (expected ~{expected:.0f} s)\n")

    runs = []
    void_runs = []
    started = time.time()
    done = 0
    for fork in range(forks):
        # Shuffle configurations within each workload group per fork, while keeping all configs
        # of a workload adjacent so compared cells run within ~1 minute of each other instead
        # of tens of minutes apart (workload order itself is also shuffled per fork).
        rng = random.Random(1000 + fork)
        order = list(workloads)
        rng.shuffle(order)
        pairs = []
        for w in order:
            shuffled = list(configs)
            rng.shuffle(shuffled)
            pairs.extend((w, c) for c in shuffled)
        for w, c in pairs:
            out_json = raw_dir / f"{w}-{c}-fork{fork}.json"
            if out_json.exists():
                out_json.unlink()
            meta = run_one(java, agent_lib, w, c, fork, ops_map[w], warmup, measure,
                           out_json, scratch, workloads_spec[w]["extra"], per_run_timeout,
                           args.cpu_list)
            if out_json.exists():
                payload = json.loads(out_json.read_text(encoding="utf-8"))
            else:
                payload = {"workload": w, "config": c, "fork": fork,
                           "measured_nanos": [], "warmup_nanos": [],
                           "gc_count": 0, "gc_millis": 0, "process_cpu_nanos": 0}
                meta.setdefault("void_reason", "Result JSON was not produced; measurement phase did not complete")
            payload["driver"] = meta

            # Cross-check per-iteration nanoTime vs currentTimeMillis recorded inside Java
            # in case a short host sleep occurred mid-measurement.
            for idx, (ns, wall_ms) in enumerate(
                    zip(payload.get("measured_nanos", []),
                        payload.get("measured_wall_millis", []))):
                if wall_ms - ns / 1e6 > SLEEP_TOLERANCE_SECONDS * 1000:
                    meta["void_reason"] = (
                        f"Measured iteration {idx} recorded {wall_ms} ms wall time vs "
                        f"{ns / 1e6:.0f} ms monotonic time (host slept mid-iteration); run voided.")
                    break

            out_json.write_text(json.dumps(payload, ensure_ascii=False, indent=2),
                                encoding="utf-8")

            voided = "void_reason" in meta
            (void_runs if voided else runs).append(payload)
            done += 1
            elapsed = time.time() - started
            remain = elapsed / done * (total_cells - done)
            mark = "  <- VOID" if voided else ""
            print(f"[{done}/{total_cells}] fork{fork} {w:8s} {c:13s} "
                  f"elapsed {meta['process_wall_seconds']:5.1f}s  "
                  f"ETA ~{remain / 60:.0f} min{mark}")
            if voided:
                print("        " + meta["void_reason"])

    machine["after"] = machine_snapshot("after")

    summary = aggregate(runs, workloads, configs, ops_map)
    result = {
        "label": label,
        "generated_at": datetime.now().strftime("%Y-%m-%d %H:%M"),
        "profile": args.profile,
        "forks": forks,
        "warmup_iterations": warmup,
        "measured_iterations": measure,
        "target_ms": target_ms,
        "configs": {k: (os.environ.get("VLX_BENCH_OTHER_AGENT") if v == "OTHER" else (v or "(no agent)"))
                    for k, v in CONFIGS.items() if k in configs},
        "ops_per_iteration": ops_map,
        "calibration_commands": calib_cmds,
        "machine": machine,
        "total_slept_seconds": sum(
            r["driver"].get("slept_seconds", 0.0) for r in runs + void_runs),
        "summary": summary,
        "void_runs": [
            {"workload": r["workload"], "config": r["config"], "fork": r["fork"],
             "reason": r["driver"]["void_reason"]}
            for r in void_runs
        ],
    }
    (out_dir / "summary.json").write_text(
        json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")

    text = render_markdown(result, workloads, configs)
    (out_dir / "summary.md").write_text(text, encoding="utf-8")
    print("\n" + text)
    print(f"Results directory: {out_dir}")

    shutil.rmtree(scratch, ignore_errors=True)
    return 0


def aggregate(runs, workloads, configs, ops_map):
    by_cell = {}
    for r in runs:
        by_cell.setdefault((r["workload"], r["config"]), []).append(r)

    out = {}
    for w in workloads:
        cell_out = {}
        base_runs = by_cell.get((w, "baseline"), [])
        base_iter_ms = [n / 1e6 for r in base_runs for n in r["measured_nanos"]]
        for c in configs:
            rs = by_cell.get((w, c), [])
            if not rs:
                continue
            iter_ms = [n / 1e6 for r in rs for n in r["measured_nanos"]]
            ops = ops_map[w]
            throughput = [ops / (ms / 1000.0) for ms in iter_ms]
            cpu_ns = sum(r["process_cpu_nanos"] for r in rs)
            wall_ns = sum(sum(r["measured_nanos"]) for r in rs)
            entry = {
                "runs": len(rs),
                # Per-fork medians: max/min spread across identical forks directly reflects host stability.
                "fork_median_ms": sorted(
                    statistics.median([n / 1e6 for n in r["measured_nanos"]]) for r in rs),
                "iteration_ms": describe(iter_ms),
                "throughput_ops_per_sec": describe(throughput),
                "cpu_seconds_per_wall_second": cpu_ns / wall_ns if wall_ns else None,
                "gc_count_total": sum(r["gc_count"] for r in rs),
                "gc_millis_total": sum(r["gc_millis"] for r in rs),
                "max_rss_bytes_median": statistics.median(
                    [r["driver"]["max_rss_bytes"] for r in rs
                     if r["driver"]["max_rss_bytes"] is not None] or [0]),
                "snapshot_bytes_median": statistics.median(
                    [r["driver"]["snapshot_bytes"] for r in rs]),
                "jitter_ns": histogram_percentiles(
                    merge_histograms([r.get("jitter_hist") for r in rs])),
            }
            lat = merge_histograms([r.get("op_latency_hist") for r in rs
                                    if r.get("op_latency_hist")])
            if lat["count"] > 0:
                entry["op_latency_ns"] = histogram_percentiles(lat)

            if c != "baseline" and base_iter_ms:
                point, lo, hi = bootstrap_ratio_ci(base_iter_ms, iter_ms)
                entry["overhead"] = {
                    "point_percent": (point - 1) * 100,
                    "ci95_low_percent": (lo - 1) * 100,
                    "ci95_high_percent": (hi - 1) * 100,
                    "significant": lo > 1.0 or hi < 1.0,
                }
            cell_out[c] = entry
        out[w] = cell_out
    return out


def fmt_bytes(n):
    if not n:
        return "-"
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024 or unit == "GB":
            return f"{n:.1f} {unit}" if unit != "B" else f"{int(n)} B"
        n /= 1024
    return str(n)


def render_markdown(result, workloads, configs):
    s = result["summary"]
    lines = []
    lines.append(f"### Batch `{result['label']}` (`{result['profile']}` profile)")
    lines.append("")
    lines.append(f"{result['forks']} forks x ({result['warmup_iterations']} warmup "
                 f"+ {result['measured_iterations']} measured iterations), "
                 f"target {result['target_ms']} ms/iteration.")
    lines.append("")

    for w in workloads:
        cells = s.get(w, {})
        if not cells:
            continue
        lines.append(f"#### Workload `{w}` ({result['ops_per_iteration'][w]:,} ops/iteration)")
        lines.append("")
        lines.append("| Config | Samples | Iteration min / p50 / p90 / p99 / max (ms) | Stdev | "
                     "Overhead | 95% CI | CPU-s/Wall-s | Peak RSS |")
        lines.append("|---|---|---|---|---|---|---|---|")
        for c in configs:
            e = cells.get(c)
            if not e:
                continue
            it = e["iteration_ms"]
            dist = (f"{it['min']:.1f} / {it['p50']:.1f} / {it['p90']:.1f} / "
                    f"{it['p99']:.1f} / {it['max']:.1f}")
            if "overhead" in e:
                o = e["overhead"]
                over = f"{o['point_percent']:+.2f}%"
                ci = f"{o['ci95_low_percent']:+.2f}% ~ {o['ci95_high_percent']:+.2f}%"
            else:
                over, ci = "baseline", "--"
            cpu = (f"{e['cpu_seconds_per_wall_second']:.2f}"
                   if e["cpu_seconds_per_wall_second"] else "-")
            lines.append(
                f"| {c} | {it['n']} | {dist} | {it['stdev']:.2f} | {over} | {ci} | "
                f"{cpu} | {fmt_bytes(e['max_rss_bytes_median'])} |")
        lines.append("")

        has_lat = any("op_latency_ns" in cells.get(c, {}) for c in configs)
        if has_lat:
            lines.append("Per-operation latency (ns, histogram bucket lower bound, <=3.1% relative error):")
            lines.append("")
            lines.append("| Config | Samples | Min | p50 | p90 | p99 | Max |")
            lines.append("|---|---|---|---|---|---|---|")
            for c in configs:
                e = cells.get(c, {})
                lat = e.get("op_latency_ns")
                if not lat:
                    continue
                lines.append(
                    f"| {c} | {lat['count']:,} | {lat['min']:,.0f} | {lat['p50']:,.0f} | "
                    f"{lat['p90']:,.0f} | {lat['p99']:,.0f} | {lat['max']:,.0f} |")
            lines.append("")

        lines.append("Scheduling jitter probe (1 ms periodic wakeup overshoot, ns):")
        lines.append("")
        lines.append("| Config | Samples | p50 | p90 | p99 | Max |")
        lines.append("|---|---|---|---|---|---|")
        for c in configs:
            j = cells.get(c, {}).get("jitter_ns")
            if not j:
                continue
            lines.append(f"| {c} | {j['count']:,} | {j['p50']:,.0f} | {j['p90']:,.0f} | "
                         f"{j['p99']:,.0f} | {j['max']:,.0f} |")
        lines.append("")

    if result.get("void_runs"):
        lines.append("#### Voided Runs")
        lines.append("")
        lines.append("| Workload | Config | Fork | Reason |")
        lines.append("|---|---|---|---|")
        for v in result["void_runs"]:
            lines.append(f"| {v['workload']} | {v['config']} | {v['fork']} | {v['reason']} |")
        lines.append("")

    m = result["machine"]
    lines.append("#### Host State")
    lines.append("")
    lines.append("| Point | Time | Load Average | Free Memory | Uptime |")
    lines.append("|---|---|---|---|---|")
    for tag in ("before", "after"):
        snap = m.get(tag)
        if not snap:
            continue
        la = snap["load_average"]
        la_text = " / ".join(f"{x:.2f}" for x in la) if la else "-"
        up = snap.get("uptime_seconds")
        up_text = f"{up / 3600:.2f} h" if up else "-"
        lines.append(f"| {snap['tag']} | {snap['time']} | {la_text} | "
                     f"{fmt_bytes(snap['free_memory_bytes'])} | {up_text} |")
    lines.append("")

    before, after = m.get("before"), m.get("after")
    if before and after and before.get("boot_time_epoch") != after.get("boot_time_epoch"):
        lines.append("**Batch spanned a system reboot (boot epoch changed); entire batch is invalid.**")
        lines.append("")
    lines.append(f"Cumulative host sleep across batch: {result.get('total_slept_seconds', 0):.0f} s "
                 "(sum of wall-minus-monotonic deltas; >0 indicates the host slept mid-batch).")
    lines.append("")
    return "\n".join(lines)


if __name__ == "__main__":
    sys.exit(main())
