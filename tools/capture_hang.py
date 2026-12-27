#!/usr/bin/env python3
"""Capture complete diagnostic state when a JVM hangs and cannot reach a safepoint.

Background: under high-thread-count benchmark workloads with the profiling agent
attached, intermittent hangs have been observed where the VM thread blocks inside
`SafepointSynchronize::begin()` waiting for `Threads_lock`, worker threads remain
active, and the process ignores `SIGTERM` indefinitely. Because such hangs can be
hard to reproduce on demand, capturing full evidence on the first occurrence is
essential: a shallow 6-frame backtrace is insufficient to identify which thread
holds `Threads_lock`.

Usage:

    # Capture immediately for a process that is already hung
    tools/capture_hang.py --pid 12345

    # Watch a running process, capture if it exceeds the deadline, and optionally kill it
    tools/capture_hang.py --watch-pid 12345 --deadline 120 --kill-after-capture

    # Launch and watch a command directly
    tools/capture_hang.py --deadline 120 -- java -agentpath:./dist/libvlxagent.so=... -jar bench.jar

Artifacts are written under `~/Temp/vlx-hang/hang-capture_<timestamp>_pid<pid>/`
along with a `summary.md` clearly listing what succeeded and what was missed.

Three hard design requirements:

1. **Every step has a timeout.** Because the target process is already stuck,
   attach-based tools like `jstack` often hang as well. The capture script itself
   must never hang.
2. **One step failing must not abort the remaining steps.** Missing `gdb`,
   insufficient privileges, or restricted kernel `stack` files are common and must
   not prevent collecting other evidence.
3. **Missing items must be stated explicitly.** A capture without full user-space
   backtraces can look complete at a glance; `summary.md` must spell out any gaps.
"""

from __future__ import annotations

import argparse
import datetime as _dt
import os
import platform
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path

# Maximum wait per capture step; attach-based tools may hang against a stuck JVM.
STEP_TIMEOUT = 45
# Maximum debugger backtrace depth; 6 frames is too shallow to find the Threads_lock holder.
BACKTRACE_DEPTH = 60
# Maximum per-thread entries to collect; caps directory/file size when thousands of threads exist.
MAX_TASKS = 400


class Capture:
    """Single hang-capture session tracking succeeded and missed steps for summary reporting."""

    def __init__(self, outdir: Path, pid: int):
        self.outdir = outdir
        self.pid = pid
        self.done: list[tuple[str, str]] = []     # (name, output artifact or note)
        self.missed: list[tuple[str, str]] = []   # (name, reason it was missed)
        # Whether full user-space backtraces for all threads were captured.
        self.critical_ok = False
        self.critical_missed = False

    # ---- Low-level actions ----

    def run(self, name: str, argv: list[str], dest: str, why_needed: str,
            timeout: int = STEP_TIMEOUT, needs_root: bool = False,
            critical: bool = False) -> None:
        """Run a command and save its output to a file; record failures without raising.

        Failure is determined strictly by a **non-zero exit code**, not by whether
        stdout is empty. A failing `jcmd` may print the PID before erroring, and a
        crashing `lldb` may echo its command; treating any stdout as success would
        falsely report a capture containing zero stack frames.

        :param critical: Mark this item as required for a usable hang diagnosis.
        """
        exe = argv[0]
        if shutil.which(exe) is None:
            self.missed.append((name, f"{exe} is not installed on this host"))
            return
        if needs_root and os.geteuid() != 0 and shutil.which("sudo") is None:
            self.missed.append((name, "requires root privileges, and sudo is not installed"))
            return
        if needs_root and os.geteuid() != 0:
            argv = ["sudo", "-n", *argv]

        path = self.outdir / dest
        try:
            proc = subprocess.run(argv, capture_output=True, timeout=timeout)
        except subprocess.TimeoutExpired:
            self.missed.append((name, f"timed out after {timeout}s ({why_needed})"))
            return
        except OSError as e:
            self.missed.append((name, f"failed to start: {e}"))
            return

        body = proc.stdout.decode("utf-8", "replace")
        err = proc.stderr.decode("utf-8", "replace")
        path.write_text(
            f"$ {' '.join(argv)}\nexit code {proc.returncode}\n\n{body}\n"
            + (f"\n---- stderr ----\n{err}\n" if err.strip() else ""),
            encoding="utf-8")

        if proc.returncode != 0:
            reason = err.strip().splitlines()[0] if err.strip() else "no stderr output"
            self.missed.append((name, f"exit code {proc.returncode}: {reason[:200]} "
                                      f"(raw output saved to `{dest}`)"))
            if critical:
                self.critical_missed = True
        else:
            self.done.append((name, dest))
            if critical:
                self.critical_ok = True

    def copy_proc(self, name: str, src: str, dest: str) -> None:
        """Copy a file from /proc; record a miss if unreadable."""
        path = Path(src)
        try:
            text = path.read_text(encoding="utf-8", errors="replace")
        except OSError as e:
            self.missed.append((name, f"cannot read {src}: {e}"))
            return
        (self.outdir / dest).write_text(text, encoding="utf-8")
        self.done.append((name, dest))

    def write(self, name: str, dest: str, text: str) -> None:
        (self.outdir / dest).write_text(text, encoding="utf-8")
        self.done.append((name, dest))


def is_alive(pid: int) -> bool:
    """Return whether the process is still running.

    Zombies count as dead. After killing a spawned child process, it remains a zombie
    until reaped, and `kill(pid, 0)` still succeeds on zombies.
    """
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True     # Process exists but belongs to another user.
    return not _is_zombie(pid)


def _is_zombie(pid: int) -> bool:
    stat = Path(f"/proc/{pid}/stat")
    if stat.exists():
        # Process comm names may contain spaces and ')', so split from the last ') '.
        text = _read(stat)
        tail = text.rsplit(") ", 1)
        return len(tail) == 2 and tail[1].startswith("Z")
    if platform.system() == "Darwin":
        try:
            out = subprocess.run(["ps", "-o", "state=", "-p", str(pid)],
                                 capture_output=True, timeout=5)
        except (OSError, subprocess.TimeoutExpired):
            return False
        return out.stdout.decode("ascii", "replace").strip().startswith("Z")
    return False


def capture_linux(cap: Capture) -> None:
    """Collect Linux diagnostics; /proc provides the primary kernel-side state."""
    pid = cap.pid
    proc = Path(f"/proc/{pid}")

    for fname in ("status", "stat", "wchan", "sched", "limits", "cmdline", "environ"):
        src = proc / fname
        if src.exists():
            cap.copy_proc(f"/proc/{pid}/{fname}", str(src), f"proc-{fname}.txt")

    # Loaded shared libraries to confirm which agent binary is attached to the target JVM.
    maps = proc / "maps"
    if maps.exists():
        try:
            text = maps.read_text(encoding="utf-8", errors="replace")
            libs = sorted({line.split()[-1] for line in text.splitlines()
                           if line.rstrip().endswith(".so") or ".so." in line})
            cap.write("Loaded shared libraries", "libraries.txt", "\n".join(libs) + "\n")
            vlx = [p for p in libs if "vlxagent" in p or "vlx" in os.path.basename(p)]
            cap.write("Loaded vlx libraries", "libraries-vlx.txt",
                      "\n".join(vlx) + "\n" if vlx else "(none; vlx agent is not loaded in this process)\n")
        except OSError as e:
            cap.missed.append(("Loaded shared libraries", f"cannot read {maps}: {e}"))

    # Per-thread kernel state and stacks (e.g., identifying threads blocked on futex).
    tasks = sorted(proc.glob("task/*"), key=lambda p: int(p.name) if p.name.isdigit() else 0)
    if not tasks:
        cap.missed.append(("Per-thread state", f"{proc}/task is empty; the process may have exited"))
        return

    truncated = len(tasks) > MAX_TASKS
    lines: list[str] = []
    stacks: list[str] = []
    wchan_counts: dict[str, int] = {}
    stack_ok = 0
    for task in tasks[:MAX_TASKS]:
        tid = task.name
        comm = _read(task / "comm").strip()
        state = _read(task / "stat").split(") ", 1)[-1].split(" ")[0] if (task / "stat").exists() else "?"
        wchan = _read(task / "wchan").strip() or "-"
        wchan_counts[wchan] = wchan_counts.get(wchan, 0) + 1
        lines.append(f"{tid:>8}  {state:<3} {wchan:<28} {comm}")
        # Reading /proc/<pid>/task/*/stack requires root and CONFIG_STACKTRACE; unreadable is normal.
        text = _read(task / "stack")
        if text.strip():
            stack_ok += 1
            stacks.append(f"==== tid {tid} ({comm}) ====\n{text}")

    header = (f"{'TID':>8}  {'S':<3} {'WCHAN':<28} COMM\n"
              f"{'-' * 8}  {'-' * 3} {'-' * 28} {'-' * 20}\n")
    note = (f"\n(Total threads: {len(tasks)}; only the first {MAX_TASKS} are listed)\n"
            if truncated else "")
    cap.write("Per-thread state", "threads-state.txt", header + "\n".join(lines) + "\n" + note)

    ranked = sorted(wchan_counts.items(), key=lambda kv: -kv[1])
    cap.write("Thread wait channels (grouped by wchan)", "threads-wchan-summary.txt",
              "\n".join(f"{n:>6}  {w}" for w, n in ranked) + "\n")

    if stacks:
        cap.write(f"Kernel stacks ({stack_ok}/{len(tasks[:MAX_TASKS])} captured)",
                  "threads-kernel-stacks.txt", "\n\n".join(stacks))
    else:
        cap.missed.append(("Kernel stacks /proc/<pid>/task/*/stack",
                           "none readable; requires root and kernel CONFIG_STACKTRACE "
                           "(retry with sudo)"))

    # Debugger user-space backtraces: the only reliable way to verify SafepointSynchronize::begin().
    cap.run("All-thread user-space backtraces (gdb)",
            ["gdb", "-p", str(pid), "-batch", "-nx",
             "-ex", "set pagination off",
             "-ex", f"thread apply all bt {BACKTRACE_DEPTH}"],
            "backtrace-gdb.txt",
            "essential for determining where the VM thread is blocked", needs_root=True, critical=True)

    cap.run("System load", ["uptime"], "system-uptime.txt", "checks for severe CPU oversubscription")
    cap.run("Per-thread process CPU usage",
            ["top", "-b", "-n", "1", "-H", "-p", str(pid)], "system-top.txt",
            "shows whether threads are burning CPU while others block on futex")
    cap.run("Memory and scheduler stats", ["vmstat", "1", "3"], "system-vmstat.txt",
            "checks for paging or scheduling pressure")


def capture_macos(cap: Capture) -> None:
    """Collect macOS diagnostics using sample and lldb (no /proc available)."""
    pid = cap.pid
    cap.run("All-thread backtraces (sample)", ["sample", str(pid), "3", "-mayDie"],
            "backtrace-sample.txt", "fastest way to capture all-thread stacks on macOS", critical=True)
    cap.run("All-thread backtraces (lldb)",
            ["lldb", "-b", "-p", str(pid),
             "-o", "thread backtrace all -c %d" % BACKTRACE_DEPTH,
             "-o", "detach"],
            "backtrace-lldb.txt", "fallback when sample cannot resolve symbols", needs_root=True)
    cap.run("Per-thread state", ["ps", "-M", "-p", str(pid)], "threads-state.txt",
            "thread state and CPU time for each thread")
    cap.run("System load", ["uptime"], "system-uptime.txt", "checks for severe CPU oversubscription")
    cap.run("Open files and sockets", ["lsof", "-p", str(pid)], "lsof.txt",
            "checks whether threads are blocked on I/O")


def capture_jvm(cap: Capture) -> None:
    """Collect JVM diagnostics. Attach tools often time out during a safepoint hang,
    which itself is useful diagnostic evidence.
    """
    pid = cap.pid
    # Prefer JDK tools under JAVA_HOME, then fall back to PATH.
    java_home = os.environ.get("JAVA_HOME", "")
    def tool(name: str) -> str:
        if java_home:
            candidate = Path(java_home) / "bin" / name
            if candidate.exists():
                return str(candidate)
        return name

    cap.run("jstack (expected to fail to attach during a safepoint hang)",
            [tool("jstack"), "-l", str(pid)], "jvm-jstack.txt",
            "attach timeout corroborates inability to reach a safepoint", timeout=30)
    cap.run("jcmd Thread.print", [tool("jcmd"), str(pid), "Thread.print"],
            "jvm-thread-print.txt", "alternate attach path distinct from jstack",
            timeout=30)
    cap.run("jcmd VM.info", [tool("jcmd"), str(pid), "VM.info"], "jvm-vm-info.txt",
            "includes safepoint statistics and recent safepoint latency", timeout=30)
    # Triggering a thread dump via SIGQUIT does not require attach and often still works when stuck.
    try:
        os.kill(pid, signal.SIGQUIT)
        cap.done.append(("Sent SIGQUIT", "thread dump is written to the target process's stdout"))
    except OSError as e:
        cap.missed.append(("Send SIGQUIT", f"failed to send signal: {e}"))


def _read(path: Path) -> str:
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return ""


def write_summary(cap: Capture, context: dict[str, str]) -> Path:
    now = _dt.datetime.now().strftime("%Y-%m-%d %H:%M")
    lines = [
        "# Hang Capture",
        "",
        f"Created: {now}",
        "",
        f"PID: {cap.pid}",
        "",
        f"Platform: {platform.platform()}",
        "",
        f"Output directory: {cap.outdir}",
        "",
    ]
    for key, value in context.items():
        lines += [f"{key}: {value}", ""]

    lines += ["## Captured", ""]
    if cap.done:
        lines += [f"- {name} -> `{dest}`" for name, dest in cap.done]
    else:
        lines += ["- Nothing was captured."]
    lines += ["", "## Missed", ""]
    if cap.missed:
        lines += [f"- {name}: {why}" for name, why in cap.missed]
    else:
        lines += ["- None; all steps succeeded."]

    lines += ["", "## Is This Capture Sufficient?", ""]
    if cap.critical_ok:
        lines += ["**Yes.** All-thread user-space backtraces were captured, which is enough to see where the VM thread is blocked.",
                  "Any missed items above are supplemental and do not block root-cause analysis."]
    elif cap.critical_missed:
        lines += ["**No.** All-thread user-space backtraces were not captured, and they are required to determine",
                  "which lock holder is blocking `SafepointSynchronize::begin()`.",
                  "",
                  "This is usually caused by insufficient permissions. **If the process is still alive, rerun immediately with sudo**:",
                  "",
                  f"    sudo {sys.argv[0]} --pid {cap.pid}",
                  "",
                  "On Linux, verify that `gdb` is installed. On macOS, `sample` does not require root;",
                  "if it also failed, the target process has likely already exited."]
    else:
        lines += ["Capture did not reach the all-thread backtrace step; the target process has likely already exited."]

    lines += ["", "## What to Inspect Next", ""]
    if platform.system() == "Linux":
        lines += [
            "1. `threads-wchan-summary.txt`: most threads blocked on `futex` indicates they are waiting on the same synchronization point.",
            "2. Search `backtrace-gdb.txt` for `SafepointSynchronize::begin`: if the VM thread is waiting on",
            "   `Threads_lock`, scan the remaining threads to find the holder.",
            "3. `jvm-jstack.txt`: an attach timeout corroborates that the JVM could not reach a safepoint.",
            "4. `system-top.txt` and `system-uptime.txt`: check whether the host was heavily oversubscribed",
            "   (e.g., high load average with competing workloads).",
        ]
    elif platform.system() == "Darwin":
        lines += [
            "1. Search `backtrace-sample.txt` for `SafepointSynchronize`: if the VM thread is blocked there,",
            "   inspect the other threads for the holder of `Threads_lock`.",
            "2. `threads-state.txt`: inspect which threads are still running versus parked.",
            "3. `jvm-jstack.txt`: an attach timeout corroborates that the JVM could not reach a safepoint.",
            "4. `system-uptime.txt`: check whether the host was heavily oversubscribed.",
            "",
            "**Note: this capture was taken on macOS, whereas the previously observed safepoint hang occurred on Linux.**",
            "While safepoint coordination is shared, OS thread scheduling and signal delivery differ, so conclusions may not transfer directly.",
        ]
    lines += [
        "",
        "After analyzing the captured evidence, record the root cause and findings in the corresponding issue tracker entry.",
        "",
    ]
    path = cap.outdir / "summary.md"
    path.write_text("\n".join(lines), encoding="utf-8")
    return path


def do_capture(pid: int, outdir: Path, context: dict[str, str]) -> Path:
    outdir.mkdir(parents=True, exist_ok=True)
    cap = Capture(outdir, pid)

    if not is_alive(pid):
        cap.missed.append(("All steps", f"process {pid} is no longer alive; nothing can be captured"))
        return write_summary(cap, context)

    system = platform.system()
    if system == "Linux":
        capture_linux(cap)
    elif system == "Darwin":
        capture_macos(cap)
    else:
        cap.missed.append(("Platform-specific diagnostics", f"no capture steps implemented for {system}"))
    capture_jvm(cap)

    return write_summary(cap, context)


def out_root() -> Path:
    """Store temporary capture directories under ~/Temp rather than /tmp."""
    return Path.home() / "Temp" / "vlx-hang"


def new_outdir(pid: int) -> Path:
    stamp = _dt.datetime.now().strftime("%Y%m%d_%H%M")
    return out_root() / f"hang-capture_{stamp}_pid{pid}"


def watch(pid: int, deadline: int, poll: int) -> int:
    """Watch a running process and trigger capture if it does not exit before deadline."""
    started = time.time()
    while True:
        if not is_alive(pid):
            elapsed = time.time() - started
            print(f"Process {pid} exited cleanly after {elapsed:.0f}s (no hang detected).")
            return 0
        elapsed = time.time() - started
        if elapsed >= deadline:
            print(f"Process {pid} has been running for {elapsed:.0f}s (exceeded {deadline}s deadline); starting hang capture.")
            return -1
        time.sleep(min(poll, max(1, deadline - elapsed)))


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Capture full diagnostic state when a JVM hangs",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__)
    parser.add_argument("--pid", type=int, help="PID of an already hung process to capture immediately")
    parser.add_argument("--watch-pid", type=int, help="Watch this PID and capture only if it exceeds --deadline")
    parser.add_argument("--deadline", type=int, default=300,
                        help="Seconds before treating the process as hung (default: 300)")
    parser.add_argument("--poll", type=int, default=5, help="Polling interval in seconds (default: 5)")
    parser.add_argument("--kill-after-capture", action="store_true",
                        help="Terminate the process after capture using SIGQUIT then SIGKILL "
                             "(SIGTERM is ineffective during this hang)")
    parser.add_argument("--outdir", help="Output directory (default: timestamped folder under ~/Temp/vlx-hang/)")
    parser.add_argument("command", nargs=argparse.REMAINDER,
                        help="Command to launch and watch, placed after --")
    args = parser.parse_args()

    command = args.command[1:] if args.command and args.command[0] == "--" else args.command

    if args.pid:
        outdir = Path(args.outdir) if args.outdir else new_outdir(args.pid)
        summary = do_capture(args.pid, outdir, {"Trigger reason": "manually specified PID"})
        print(f"Capture complete. Summary: {summary}")
        return 0

    if args.watch_pid:
        pid = args.watch_pid
        if watch(pid, args.deadline, args.poll) == 0:
            return 0
        outdir = Path(args.outdir) if args.outdir else new_outdir(pid)
        summary = do_capture(pid, outdir, {
            "Trigger reason": f"watched process did not exit within {args.deadline}s",
        })
        print(f"Capture complete. Summary: {summary}")
        if args.kill_after_capture:
            kill(pid)
        return 1

    if command:
        proc = subprocess.Popen(command)
        print(f"Started PID {proc.pid} with {args.deadline}s deadline: {' '.join(command)}")
        started = time.time()
        while proc.poll() is None and time.time() - started < args.deadline:
            time.sleep(min(args.poll, 1))
        if proc.poll() is not None:
            elapsed = time.time() - started
            print(f"Command exited on its own with code {proc.returncode} after {elapsed:.0f}s.")
            return proc.returncode
        print(f"Command did not exit within {args.deadline}s; starting hang capture.")
        outdir = Path(args.outdir) if args.outdir else new_outdir(proc.pid)
        summary = do_capture(proc.pid, outdir, {
            "Trigger reason": f"command exceeded {args.deadline}s deadline: {' '.join(command)}",
        })
        print(f"Capture complete. Summary: {summary}")
        kill(proc.pid, proc)
        return 1

    parser.print_help()
    return 2


def kill(pid: int, child: subprocess.Popen | None = None) -> None:
    """Terminate the hung process: send SIGQUIT for a thread dump, then SIGKILL.

    SIGTERM is skipped because in safepoint hangs the target JVM ignores SIGTERM
    indefinitely.

    :param child: Pass the Popen handle if this script spawned the process so it is
                  reaped instead of remaining a zombie.
    """
    for sig, wait in ((signal.SIGQUIT, 3), (signal.SIGKILL, 2)):
        if not is_alive(pid):
            break
        try:
            os.kill(pid, sig)
        except OSError:
            break
        time.sleep(wait)
        if child is not None:
            try:
                child.wait(timeout=wait)
            except subprocess.TimeoutExpired:
                pass
    if child is not None:
        try:
            child.wait(timeout=2)
        except subprocess.TimeoutExpired:
            pass
    if is_alive(pid):
        print(f"Process {pid} survived SIGKILL; it is likely stuck in uninterruptible kernel state (D) and requires a host reboot.")


if __name__ == "__main__":
    sys.exit(main())
