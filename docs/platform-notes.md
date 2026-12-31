# Platform Differences Notes

- Created: 2026-08-20 18:20

- Updated: 2026-12-31 15:52

This document records **empirically measured** behavioral differences across macOS, Linux, and Windows rather than assumptions inferred from documentation. Each item notes how it was tested, and anything not yet measured is explicitly marked as unverified.

## Reference Test Environments

| | macOS ARM64 | Linux x86_64 | Linux aarch64 (Container) | Windows x64 |
| --- | --- | --- | --- | --- |
| Environment | Apple Silicon, macOS, JDK 21 | Ubuntu 22.04, 4 vCPU, 8 GiB RAM, OpenJDK 21 | `eclipse-temurin:21-jdk` (`linux/arm64`) container | Windows 10 x64, MSVC 2022, Cygwin 3.6.0, Zulu JDK 21 |
| Architecture | ARM64 | x86_64 | aarch64 | x86_64 |
| Page Size | 16,384 bytes | 4,096 bytes | 4,096 bytes | 4,096 bytes |

### Key Cross-Platform Findings

- **Do not call `GetEnv` on newly created threads inside a signal handler (Linux, macOS).** A new thread's first access to `libjvm` thread-local storage can invoke `malloc`. If a sampling signal interrupts that thread while it already holds the allocator lock, the thread deadlocks and stalls the entire JVM. On Linux, this reproduced in 6 out of 6 runs before the fix. The sampler now queries `GetEnv` only for threads known prior to attach. See [Zero-Allocation Audit](zero-allocation-audit.md) Section 4.7.
- **Java's `ProcessBuilder` on Windows does not escape double quotes inside arguments.** `sh -c` scripts sent to containers lose quotes and split paths containing spaces. `vlx-cli` now quotes arguments explicitly according to `CommandLineToArgvW` rules.
- **Windows `kubectl cp` treats drive letters as Pod names.** When a local path starts with a drive letter (such as `D:`), `vlx-cli` switches to the `exec` channel instead.
- **Windows has no `SIGTERM`.** Force-killing `vlx-server` (including via Cygwin `kill`, which maps to `TerminateProcess`) bypasses JVM shutdown hooks and prevents exit snapshots from being written. Launchers can pass `--exit-on-stdin-eof` and close `stdin` for graceful shutdown.
- **Native Windows Python piping into Cygwin `ssh`.** When feeding a script over `stdin`, Cygwin `ssh` may remain open after the remote command finishes. Pass the remote command on the command line and connect `stdin` to `os.devnull`.
- **Non-UTF-8 locales on Linux, containers, and non-interactive SSH.** If `LANG` is unset or references an uninstalled locale (such as an uninstalled `zh_CN.UTF-8`), `locale charmap` falls back to `ANSI_X3.4-1968`, causing Java to replace non-ASCII characters with `?` and throw `InvalidPathException` on non-ASCII filenames. Always export `LANG=en_US.UTF-8` or `LANG=C.UTF-8`.
- **Memory-constrained Linux hosts.** Middleware container tests (Redis, MongoDB, Kafka, Artemis, Cassandra) require more than 3 GiB of available RAM and must be skipped or given explicit memory limits on small hosts.

## 1. Executive Summary

When porting to Linux, **the C++ agent compiled and ran without changing a single line of native code**: `./build.sh native`, `./build.sh java`, and `mvn test` all passed, and signal sampling, heap dumps, snapshot writing, and CLI analysis worked end to end.

However, "compiles and runs" does not mean "bug-free." Running stack-overflow fault injection on Linux immediately crashed the JVM — exposing a latent cross-platform bug that had merely manifested as a hang on macOS (see Section 5). **The biggest payoff of testing on another OS is often not finding porting issues, but seeing existing bugs fail much more loudly.**

Pure porting work was largely limited to the benchmark driver (`vlx-bench/driver/run_bench.py`), which originally depended on BSD-only commands.

The sections below are ordered by practical impact.

## 2. Alternate Signal Stack: Identical Behavior on Linux and macOS

`sampler_signal.cpp` calls `AsyncGetCallTrace` inside a signal handler wrapped in `sigsetjmp`/`siglongjmp` with a custom `SIGSEGV` guard. The handler registers `SA_ONSTACK` so it runs on HotSpot's per-thread alternate signal stack.

An earlier code comment worried that bypassing `sigreturn` via `siglongjmp` might leave the kernel's `SS_ONSTACK` flag stuck on Linux/glibc, preventing subsequent signals from switching to the alternate stack.

**Empirical measurement disproved this concern — both platforms behave identically.** Using `vlx-bench/probes/altstack_probe.c` on Linux (five rounds on the main thread and five identical rounds on a worker thread):

```text
=== libc 2.35 | mode: with RearmAltStack ===
[main  ] altstack range [0x5889234fb2b0, 0x5889235032b0) size 32768
[main  ] round 1 | in-handler: ss_flags=1(SS_ONSTACK)  sp_on_altstack=1 | after siglongjmp: ss_flags=0(clear) | rearm: before=0(clear) rc=1 errno=0(-)
[main  ] round 2 | in-handler: ss_flags=1(SS_ONSTACK)  sp_on_altstack=1 | after siglongjmp: ss_flags=0(clear) | rearm: before=0(clear) rc=1 errno=0(-)
[main  ] round 3 | in-handler: ss_flags=1(SS_ONSTACK)  sp_on_altstack=1 | after siglongjmp: ss_flags=0(clear) | rearm: before=0(clear) rc=1 errno=0(-)
[main  ] round 4 | in-handler: ss_flags=1(SS_ONSTACK)  sp_on_altstack=1 | after siglongjmp: ss_flags=0(clear) | rearm: before=0(clear) rc=1 errno=0(-)
[main  ] round 5 | in-handler: ss_flags=1(SS_ONSTACK)  sp_on_altstack=1 | after siglongjmp: ss_flags=0(clear) | rearm: before=0(clear) rc=1 errno=0(-)
```

Three questions were answered:

- **Inside the handler:** `ss_flags = 1` (`SS_ONSTACK`) and `sp_on_altstack = 1`, confirming execution on the alternate stack.
- **After `siglongjmp`:** `ss_flags = 0`; the flag is not stuck.
- **Subsequent signals:** All five consecutive rounds switched to the alternate stack (`sp_on_altstack = 1`) with zero degradation.

Running the same probe on macOS ARM64 produced identical field-by-field output, and running with `norearm` (skipping re-arming) produced the exact same results.

`vlx-bench/probes/onstack_mech.c` explained why: installing a handler **without** `SA_ONSTACK` reads `ss_flags = 0` even while inside the signal handler. The kernel does not store a sticky enter/exit flag; it computes `SS_ONSTACK` dynamically on `sigaltstack` by checking whether the current stack pointer lies within the configured alternate stack bounds. Once `siglongjmp` returns to the normal stack, the stack pointer leaves that range and `ss_flags` is immediately `0`.

Consequently, `RearmAltStack()` always hits its early return (`before=0`, `rc=1`) on both Linux and macOS, never issuing a `sigaltstack` write (and never risking `EPERM`). It is kept as a cheap read-only safeguard for other Unix variants.

## 3. Monotonic Clocks: 9.4 s Offset on macOS, Identical on Linux

`NanoTime()` in `profiler.cpp` standardizes on `clock_gettime(CLOCK_MONOTONIC)` because `std::chrono::steady_clock` does not share the same epoch on macOS. Measured with `vlx-bench/probes/clockdiff.cpp`:

| Metric | macOS ARM64 | Linux x86_64 |
| --- | --- | --- |
| `steady_clock` minus `CLOCK_MONOTONIC` | `+9.366343 s` (identical across 3 runs) | `~0` (`1.3 us`, `41 ns`, `0 ns` across 3 runs — call latency only) |
| `CLOCK_MONOTONIC_RAW` minus `CLOCK_MONOTONIC` | `+9.366342 s` | `-0.270161 s` |
| `clock_getres(CLOCK_MONOTONIC)` | `1000 ns` | `1 ns` |
| Min non-zero delta across 10,000 consecutive calls | `1000 ns` | `30 ns` |

Key takeaways:

- **On macOS, `steady_clock` maps to `CLOCK_MONOTONIC_RAW`**, matching its `+9.366342 s` offset over `CLOCK_MONOTONIC` (accumulated machine sleep time). Unifying on `CLOCK_MONOTONIC` is required on macOS so CPU sample timestamps and allocation timestamps stay aligned across sleep cycles.
- **On Linux, glibc's `steady_clock` already uses `CLOCK_MONOTONIC`**, making the unification a no-op on Linux while keeping cross-platform code consistent.
- **Effective timestamp resolution differs by >30x** (`1 us` on macOS vs. `~30 ns` on Linux). This does not affect millisecond-scale sampling, but sub-microsecond per-call timing on macOS will quantize to 1 us.
- On Linux, the `-0.27 s` difference between `CLOCK_MONOTONIC` and `CLOCK_MONOTONIC_RAW` reflects normal NTP rate adjustments over 17 days of uptime.

## 4. Sampling Timer (`ITIMER_PROF`): 1 ms Floor on Linux, ~3% Drift on macOS

The agent's `interval=` option configures `setitimer(ITIMER_PROF)`. Because kernels account CPU time in scheduler ticks, the requested interval is not always the delivered interval. Measured with `vlx-bench/probes/itimer_res.c` burning 3 seconds of CPU time on an idle machine (pinned with `taskset -c 6` on Linux):

| Requested Interval | Linux Actual / Ideal | Linux Avg Interval | macOS Actual / Ideal | macOS Avg Interval |
| --- | --- | --- | --- | --- |
| `100 us` | **0.10** | **997 us** | 0.85 | 118 us |
| `1 ms` | 1.00 | 1,000 us | 0.96 | 1,040 us |
| `4 ms` | 1.00 | 4,000 us | 0.97 | 4,121 us |
| `10 ms` (default) | 1.00 | 10,001 us | 0.97 | 10,309 us |
| `20 ms` | 1.00 | 20,001 us | 0.97 | 20,548 us |

Two conclusions:

- **Linux enforces a silent 1 ms hard floor.** Requesting `100 us` still reads back as `100 us` from `getitimer`, yet signals arrive every `997 us` (one-tenth of the requested density). At `>= 1 ms`, Linux delivery is highly accurate (`10,001 us` at `10 ms`).
- **macOS has no 1 ms floor** (`100 us` still delivers 85% of ideal), **but runs systematically ~3% slower across every interval** (`10,309 us` at `10 ms`). Proportional flame graphs are unaffected, while absolute time estimates computed as `samples * interval` underestimate by ~3%.

The default `10 ms` interval sits comfortably inside the reliable range on both operating systems.

## 5. Nested `SIGPROF` Inside HotSpot's `SIGSEGV` Handler

This cross-platform bug was uncovered on Linux because of how the two kernels handle a **synchronous fault while `SIGSEGV` is masked**.

Failure chain: a recursive thread hits its stack guard page -> `SIGSEGV` (kernel masks `SIGSEGV`) -> our handler sees the fault is not ours and chains to HotSpot -> while HotSpot handles the stack overflow, `SIGPROF` arrives -> the sampler enters stack walking and dereferences an invalid address -> **a synchronous `SIGSEGV` occurs while `SIGSEGV` is masked**.

| | Linux x86_64 | macOS ARM64 |
| --- | --- | --- |
| Behavior | Process terminates immediately with exit code 139 and core dump | Faulting instruction retries infinitely; thread **hangs**, process never exits |
| `hs_err` file | None | None |
| Appearance during tests | Unmistakable crash | Looks like a slow or stuck run, easily mistaken for host contention |

`vlx-bench/probes/nested_guard.c` reproduces this on both platforms. Linux output:

```text
########## Without masking (broken) ##########
1. Verify jump guard standalone
  [sampler entry] SIGSEGV unmasked, SIGPROF unmasked
  Recovered 1 time; guard works standalone
2. Trigger nested fault: forward non-owned SIGSEGV, deliver SIGPROF during chained handler
  [after forwarding to previous handler] SIGSEGV masked, SIGPROF unmasked
  [sampler entry] SIGSEGV masked, SIGPROF masked
exit_code=139

########## With masking (fixed) ##########
2. Trigger nested fault: forward non-owned SIGSEGV, deliver SIGPROF during chained handler
  [after forwarding to previous handler] SIGSEGV masked, SIGPROF masked
  [sampler entry] SIGSEGV unmasked, SIGPROF masked
Survived: sampler entered 2 times, recovered 2 times
exit_code=0
```

On macOS, running the unfixed case prints `[sampler entry] SIGSEGV masked` and hangs indefinitely until manually killed; with the fix (blocking `SIGPROF` during the `SIGSEGV` handler), macOS matches Linux, recovers cleanly twice, and exits with code 0.

**Lesson:** On macOS, "did not crash" does not prove "no bug."

## 6. `SIGPROF` Pinning to One Thread After `siglongjmp` (macOS)

Investigating why stack-walk success rates dropped under fault injection revealed a surprising macOS behavior:

**Once fault recovery triggers `siglongjmp` with signal-mask restoration, `SIGPROF` permanently pins to that single thread and never self-recovers, effectively breaking CPU sampling.** The culprit is not the crash, `AsyncGetCallTrace`, or JVM state — it is the `sigprocmask` performed by `sigsetjmp(buf, 1)`.

### Minimal Non-JVM Reproduction

`vlx-bench/probes/sigprof_pin.c` spawns 8 identical compute threads with `setitimer(ITIMER_PROF)` every 10 ms and performs a `sigsetjmp`/`siglongjmp` jump every 20 signals. The only variable is the second argument to `sigsetjmp` (`1` restores the signal mask via `sigprocmask`; `0` does not). Output on macOS ARM64:

```text
=== mode: nojump ===            control (never jumps)
total signals: 662, jumps: 0
worker-0             95    14.4%
worker-1             62     9.4%
...
worker threads receiving signals: 8 / 8

=== mode: savemask ===          jumps and restores mask (sigsetjmp(..., 1))
total signals: 1000, jumps: 50
worker-0              0     0.0%
worker-1              0     0.0%
worker-2              0     0.0%
worker-3              0     0.0%
worker-4              0     0.0%
worker-5              0     0.0%
worker-6           1000   100.0%
worker-7              0     0.0%
worker threads receiving signals: 1 / 8

=== mode: nomask ===            jumps without restoring mask (sigsetjmp(..., 0))
total signals: 1525, jumps: 77
worker-0            197    12.9%
worker-1            184    12.1%
...
worker threads receiving signals: 8 / 8
```

### Real JVM Measurements

Running `examples/StackStressApp.java` with `VLX_STACKWALK_FAULT_INJECT=5` across three runs each:

| Condition | Threads Receiving Signals | Stack-Walk Success Rate |
| --- | --- | --- |
| No fault injection | 32 / 34 / 34 | 84.5% / 84.6% / 83.7% |
| 1/5 injection, `sigsetjmp(..., 1)` | 4 / 2 / 4 | 71.4% / 0.3% / 52.6% |
| 1/5 injection, `sigsetjmp(..., 0)` | 32 / 32 / 33 | 66.0% / 65.5% / 65.6% |

The wild variance in row 2 (`0.3%` to `71.4%`) depended entirely on which thread got pinned: pinning on `C1 CompilerThread0` yielded `0.3%` (compiler threads are never in Java frames, so `ASGCT` returns `-3`), whereas pinning on a `deopt-*` thread yielded ~40%. Row 3's ~65.5% is the expected rate under 1/5 fault injection (`84% * 0.8 = 67%`).

### Disproved Hypothesis and Ruled-Out Workarounds

- **Disproved: "JVM stack-walk state was not restored cleanly."** Measuring the success rate of the next walk conditioned on whether the previous walk caught a fault showed no degradation (in fact slightly higher): `59.8%` vs. `63.5%`, `59.9%` vs. `62.0%`, and `59.6%` vs. `64.4%` across three runs.
- **Did not help:** Redirecting `ucontext` PC to return cleanly through `sigreturn` still pinned; re-arming `setitimer` after every recovery still pinned.
- **Fixed cleanly:** Skipping `sigprocmask` (`sigsetjmp(..., 0)`) restored uniform signal distribution across all threads.

### Likely Kernel Cause and Linux Status

*(Unverified hypothesis — not inspected in XNU source)*: XNU processes `ITIMER_PROF` expiration in `bsd_ast()` against the current thread's CPU accounting; invoking a mask-changing syscall inside the signal handler likely re-triggers AST handling on that thread, creating a feedback loop that continually charges the timer to the same thread.

`sigprof_pin.c` has not yet been run across all three modes on Linux. Because Linux delivers `ITIMER_PROF` as a process-directed signal with different thread selection logic, it likely behaves differently, but should still be verified empirically before assuming parity.

## 7. Benchmark Driver Porting (`vlx-bench/driver/run_bench.py`)

`vlx-bench/driver/run_bench.py` originally relied on macOS/BSD utilities:

| Purpose | macOS Command | Linux Behavior | Linux Replacement |
| --- | --- | --- | --- |
| Peak RSS | `/usr/bin/time -l` | **Fails with `invalid option -- 'l'` (non-zero exit)** | `/usr/bin/time -v` (value in KiB, multiply by 1024) |
| Available memory | Sum of `vm_stat` page counts | Command not found | `MemAvailable` in `/proc/meminfo` |
| Boot time | `sysctl -n kern.boottime` | Command not found | `btime` in `/proc/stat` |
| Top CPU processes | `ps -A -o %cpu,comm -r` | `unsupported SysV option` | `ps -A -o %cpu,comm --sort=-%cpu` |
| CPU model | `sysctl -n machdep.cpu.brand_string` | Command not found | `model name` in `/proc/cpuinfo` |
| OS version | `sw_vers` | Command not found | `PRETTY_NAME` in `/etc/os-release` |
| Total memory | `sysctl -n hw.memsize` | Command not found | `MemTotal` in `/proc/meminfo` |
| Thermal throttling | `pmset -g therm` | Command not found | `/sys/class/thermal/thermal_zone*` |
| Performance/efficiency cores | `sysctl -n hw.perflevel0.logicalcpu` | Not applicable | Omitted |
| Agent library name | Hardcoded `libvlxagent.dylib` | File not found | Platform-specific `.so` |

The `/usr/bin/time -l` failure was fatal because the driver treated any non-zero exit code as a crashed benchmark cell, invalidating every run.

## 8. Linux-Only Capabilities

- **CPU affinity pinning.** `taskset -c` pins workloads to specific cores; macOS exposes no public CPU affinity API. The benchmark driver supports `--cpu-list` and applies it to both calibration and measurement runs (pinning only measurement skews calibrated workload size).
- **cgroup v2 `cpuset`.** On Linux hosts with `cpuset` enabled in the root controller, background services can be moved off dedicated cores even without kernel `isolcpus`.
- **Direct `/proc` metrics** that require Mach APIs or do not exist on macOS:

| Linux Path | Metric | macOS Equivalent |
| --- | --- | --- |
| `/proc/self/statm` | Process RSS (pages * `getpagesize()`) | `task_info(MACH_TASK_BASIC_INFO)` (`resident_size`) |
| `/proc/stat` (`btime`) | Boot timestamp | `sysctl kern.boottime` |
| `/proc/meminfo` | Memory breakdown including `MemAvailable` | `vm_stat` page counters only |
| `/proc/self/task/<tid>/stat` | Per-thread user/kernel CPU time | `thread_info(THREAD_BASIC_INFO)` (requires Mach port) |
| `/proc/self/status` (`VmHWM`) | Live peak RSS | End-of-process `/usr/bin/time` only |
| `/proc/cmdline` | Kernel boot flags (e.g., `isolcpus`) | None |

Note: `/proc/self/task/<tid>/stat` offers direct per-thread CPU time on Linux, whereas current agent telemetry uses `getrusage(RUSAGE_SELF)` for portable process-level CPU time.

## 9. Memory Accounting (`ProcessRssBytes`)

`ProcessRssBytes()` in `heap_dumper.cpp` uses `task_info(MACH_TASK_BASIC_INFO)` (`resident_size`, in bytes) on macOS and the second field of `/proc/self/statm` multiplied by `getpagesize()` on Linux. Both measure resident set size including shared pages.

**Watch out for page size differences:** macOS ARM64 uses **16,384-byte** pages while Linux x86_64 uses **4,096-byte** pages. Hardcoding `* 4096` would underreport macOS RSS by 4x; always use `getpagesize()`.

The Linux `#elif defined(__linux__)` heap-dump path was verified on `BigHeapApp` with `heap=true`: 177,227 objects, 20,456,433 references, 3,289 GC roots, 1,210 ms merge time, 0 out-of-bounds edges dropped, exit code 0; `vprof heap` parsed the snapshot and rendered both the class histogram and dominator tree cleanly.

## 10. macOS-Only Layer: Mach Exceptions

On Linux, an invalid memory access directly generates `SIGSEGV`. On macOS, hardware faults first pass through **Mach exceptions** (`EXC_BAD_ACCESS`), which can prevent a `SIGSEGV` handler from ever running.

### Fault Dispatch Pipeline

The macOS kernel converts a memory fault into a Mach `EXC_BAD_ACCESS` message and queries exception ports in strict order: **thread port -> task port -> host port**. Only if none of them claims the exception does the BSD layer translate it into `SIGSEGV` or `SIGBUS`.

Therefore, a BSD signal handler alone works on macOS **only if no debugger, crash reporter (Crashlytics, Sentry, Breakpad), or other native agent has claimed the task exception port**.

Port behaviors:

- `EXCEPTION_DEFAULT`: returning `KERN_SUCCESS` tells the kernel "fixed, re-execute the faulting instruction." If nothing was actually repaired, **the instruction faults in an infinite loop**.
- `EXCEPTION_STATE_IDENTITY`: returning `KERN_SUCCESS` along with a modified thread state updates registers (including PC), enabling real recovery.
- Returning `KERN_FAILURE` from any behavior declines the exception and forwards it to the next level.

### Empirical Probe Results (`vlx-bench/probes/machexc_probe.c`)

Reading the guard page below a pthread's stack with a simulated third-party task port (`[task]`):

```text
=== Case A: Task port returns KERN_SUCCESS, no thread port ===
[task  ] exception #1 id=2405, replying claim
[task  ] exception #100000 id=2405, replying claim
[task  ] exception #300000 id=2405, replying claim
[task  ] same instruction redelivered 300,000 times -> infinite retry loop

=== Case B: Same task port, thread port installed ===
[server] #1 | exception=1 codeCnt=2 code0=2 code1=0x16bb36000 | pc=0x1043e55c4
[worker] jumped out of fault, reason=42, catch called 1 time, BSD signals 0
[worker] task port invocations: 0
Result: recovered

=== Case C: Task port returns KERN_FAILURE, no thread port ===
[task  ] exception #1 id=2405, replying decline
[bsd   ] signal 10 si_code=1 si_addr=0x16b4fa000
Result: forwarded to BSD signal

=== Case D: Thread port installed, fault outside recovery window ===
[server] #1 | intentionally returning KERN_FAILURE
[task  ] exception #1 id=2405, replying decline
[bsd   ] signal 10 si_code=1 si_addr=0x16b07e000
[worker] task port invocations: 1
Result: forwarded cleanly to task port and then BSD signal
```

Conclusions:

1. **Thread ports take precedence over task ports** (Case B: task port saw 0 exceptions), allowing the agent to protect itself without touching task-level handlers.
2. **Returning `KERN_FAILURE` forwards cleanly** without retry loops (Cases C and D).
3. **Infinite hangs stem from returning `KERN_SUCCESS` without advancing PC or fixing the mapping** (Case A).
4. Guard-page faults arrive with `code[0] = 2` (`KERN_PROTECTION_FAILURE`) and translate to `SIGBUS` (10) with `si_code = 1` (`BUS_ADRALN`) even on aligned addresses — **never rely on `si_code` to test alignment on macOS**.

### Reply Message Pitfalls (`EXCEPTION_STATE_IDENTITY`)

Tested against MIG's `mach_exc_server` (request ID 2407, reply ID 2507):

| Mutation | Kernel Behavior |
| --- | --- |
| Zero out NDR | Still accepted |
| Copy `msgh_bits` verbatim from request | **Ignored**; falls through to BSD signal |
| Omit `+100` on `msgh_id` | **Ignored**; falls through to BSD signal |
| Omit `flavor` field in reply size (312 vs. 316 bytes) | **Ignored**; falls through to BSD signal |
| Non-null `msgh_local_port` | **`mach_msg` fails (`MACH_SEND_INVALID_RIGHT`)**; faulting thread stays frozen in kernel |

Correct reply construction: keep only the remote bits in `msgh_bits` (clear `MACH_MSGH_BITS_COMPLEX` and local bits), copy `msgh_remote_port`, set `msgh_local_port = MACH_PORT_NULL`, and set `msgh_id = req_id + 100`. On ARM64, the request layout is 364 bytes and requires `#pragma pack(4)` to prevent padding before `code[2]`.

### JDK 21 Task-Port Behavior

Inspecting task exception ports on JDK 21.0.10 at agent startup shows only `EXC_MASK_RESOURCE` (`0x800`), not `EXC_MASK_BAD_ACCESS` (`0x2`):

```text
[Mach guard] task port #2: mask=0x800 port=26883 behavior=0xa0000004 flavor=1
[Mach guard] thread port #0: mask=0x2 port=26627 behavior=0x80000003 flavor=6
```

Thus HotSpot on JDK 21.0.10 does not intercept `EXC_BAD_ACCESS` at the task level; memory faults reach BSD signals directly unless a third-party crash reporter or debugger claims the task port. Thread-level Mach protection remains necessary specifically for processes that load such third-party handlers.

### Overhead of Thread-Level Mach Exception Ports

Because HotSpot uses `EXC_BAD_ACCESS` internally for implicit null checks, safepoint polling, and stack-overflow detection, every fault traverses the agent's exception server thread once thread ports are installed. Benchmarked across 20,000 faults x 3 runs (<2% variance):

| Configuration | Latency per Fault |
| --- | --- |
| No thread port (direct to BSD signal) | `1.70 us` |
| Thread port installed, declining (`KERN_FAILURE`) | `12.1 us` |
| Thread port installed, PC recovery (`KERN_SUCCESS`) | `9.8 us` |

Each non-profiler fault adds ~`10.4 us`. Under heavy fault stress (`StackStressApp` for 30 s: 6,500–8,500 exceptions, ~280/s), total overhead is ~2.9 ms/s (~0.3% of one core). Installing ports costs 6–16 us per thread; periodic scanning every 200 ms totals 11–14 ms over 30 s.

### Lesson Learned: Exact Stack-Bounds Ownership Matching

Determining whether a fault belongs to the profiler's active stack walk must never rely on approximate heuristics. An initial check ("faulting SP within 1 MiB of entry SP") crashed in 2 out of 3 runs because macOS allocates adjacent 512 KiB–1 MiB thread stacks contiguously, causing HotSpot implicit null checks on neighboring threads to be hijacked.

The fix computes exact per-thread stack bounds: upper bound = SP at walk entry; lower bound = `pthread_get_stackaddr_np` minus `pthread_get_stacksize_np`. Both functions read pthread struct fields without syscalls or locks and are signal-safe. Thread stacks never overlap; if bounds cannot be queried, the walk is not registered and falls back cleanly.

## 11. Known Open Items and Operational Notes

- **OS thread ID currently `-1`.** `ThreadInfo::os_thread_id` in `thread_registry.h` defaults to `-1` and is not yet populated in `Register()`. Cross-platform sources would be Linux `gettid()` (or `syscall(SYS_gettid)` prior to glibc 2.30), macOS `pthread_threadid_np()`, and Windows `GetCurrentThreadId()`.
- **Distinguishing GC thrashing and OOM kills from exit deadlocks.** On memory-constrained Linux hosts, default JVM heap sizing (25% of physical RAM) can trigger severe GC pauses during shutdown or cause the Linux OOM killer to terminate the JVM with exit code `137` (`dmesg`: `Out of memory: Killed process`). Always check `-Xmx` and `dmesg` before diagnosing a slow exit or exit code 137 as an agent deadlock.

## 12. Linux aarch64 Container Verification

Full build, unit test, and integration verification runs inside an unprivileged `eclipse-temurin:21-jdk` (`linux/arm64`) container (`build-essential`, `cmake`, `ninja`, `zlib1g-dev`, `maven`, Node.js, and `pnpm >= 10.16`) with `LANG=en_US.UTF-8`.

- **No `--privileged` or extra capabilities required.** `SIGPROF` sampling, heap traversal, and 3 GiB inspection workloads all run under default container privileges.
- **4 KiB page-size verification.** Heap spilling and section 21 `mmap` binary search passed with 2,000,000 objects and 6,000,000 edges.
- **`ClassValue` and JNI symbol resolution.** HTTP and JDBC probes split shared SQL statements cleanly across endpoints, and JVM native method resolution located agent-exported JNI symbols reliably.
- **Frontend `pnpm` version requirement.** `vlx-web/pnpm-workspace.yaml` uses `allowBuilds`, introduced in `pnpm 10.16`. Older versions such as `pnpm 9.15` fail with `packages field missing or empty`.
- **Portable helper scripts.** Always select `.dylib` vs. `.so` via `uname -s`, discover `JAVA_HOME` portably (`java_home` on macOS, `javac` on `PATH` on Linux), and fall back to a socket bind check when `lsof` is absent in minimal containers.

## 13. Exception Profiling Overhead

Measured on macOS ARM64 (JDK 21.0.10) with `examples/ExceptionStormApp.java` (40,000 throws per run, median of 5 runs):

| Configuration | Avg Time per Throw | Relative to No Agent |
| --- | --- | --- |
| No agent | `0.73 us` | 1.0x |
| Agent attached, `exceptions=true` omitted | `0.72 us` | No measurable difference |
| Agent attached, `exceptions=true` | `3.33 us` | 4.6x |
| Agent attached, `exceptions=true,maxexceptionspersecond=1` | `3.34 us` | 4.6x |

Throttling to 1 exception/sec returns on the first line of the agent callback for 99.99% of throws, yet per-throw latency stays at `3.34 us`. The cost lives inside HotSpot's event dispatch path whenever `can_generate_exception_events` is requested.

Design conclusions:

1. **Exception recording must default to disabled.** Rate limiting controls snapshot size, not CPU overhead.
2. **Zero overhead when disabled.** The agent requests `can_generate_exception_events` only when `exceptions=true` is explicitly configured.

At the default rate cap of 50,000 exceptions/sec and `~2.6 us` net delta per throw, worst-case overhead is approximately 13% of one CPU core under continuous exception storms, and proportionally smaller in normal applications.

## 14. Virtual Thread Mount/Unmount Events (JDK 21 HotSpot Extensions)

Empirically verified on JDK 21.0.10 (macOS ARM64) when implementing mounted CPU attribution. None of these details are part of the standard JVMTI specification, and getting them wrong fails silently:

1. **HotSpot extension events, not standard `jvmti.h` IDs.** `GetExtensionEvents` returns:
   - `com.sun.hotspot.events.VirtualThreadMount` (ID `48` on JDK 21.0.10)
   - `com.sun.hotspot.events.VirtualThreadUnmount` (ID `47` on JDK 21.0.10)
   IDs count downward from `JVMTI_MIN_EVENT_TYPE_VAL` (50). **Never hardcode these numbers**; query them dynamically at startup.
2. **Two-step subscription is mandatory.** `SetExtensionEventCallback` returns `JVMTI_ERROR_NONE` yet delivers **0 events** until you also call `SetEventNotificationMode(JVMTI_ENABLE, (jvmtiEvent)event_id, nullptr)`. With both calls, 200 virtual threads running 1,000 park/unpark cycles delivered all 1,200 mount events.
3. **Callback signature must be variadic.** `jvmtiExtensionEvent` is `void (JNICALL *)(jvmtiEnv*, ...)`. On Apple ARM64, variadic arguments pass on the stack while fixed parameters pass in registers. Declaring a fixed-parameter callback passes garbage `JNIEnv*`/`jthread` pointers and crashes inside G1 GC barriers.
4. **TLS lookup inside callbacks: `nullptr` is ~100x faster than passing `jthread`.** Inside mount/unmount callbacks, `GetCurrentThread` always equals the virtual thread (2,400/2,400 verified) and both lookups return the exact same TLS pointer, but with dramatically different cost:

| Call | Latency |
| --- | --- |
| `GetThreadLocalStorage(nullptr, &p)` | `32 ns` |
| `GetThreadLocalStorage(vthread, &p)` | `3,141 ns` |

Passing `vthread` resolves the `jthread` via `JvmtiVTMSTransitionDisabler` while already inside a VTMS transition callback. Always pass `nullptr`.

5. **Observed event ordering** (200 virtual threads, 1,000 park/unpark cycles):
   - `Mount` before `VirtualThreadStart`: `0`
   - First `Mount` after `VirtualThreadStart`: `200 / 200`
   - Consecutive `Mount` without `Unmount`: `0`
   - Consecutive `Unmount` without `Mount`: `0`
   - Still mounted at `VirtualThreadEnd`: `0` (`200` already unmounted)

   Even though HotSpot guarantees strict alternation (`Start -> Mount <-> Unmount -> End`), accounting remains idempotent so future JDK changes cannot double-count mounted time.

## 15. Static Signal-Path Auditing and Cross-Platform Tooling Notes

### ELF Signal-Path Static Audit (Linux x86_64 and aarch64)

`tools/signal_path_scan.py` statically audits the signal-handler call graph against async-signal-safety boundaries (rejecting `malloc`/`new`/`free`, mutexes, C++ exceptions, dynamic TLS resolution, unknown targets, and excess indirect calls):

- **Linux x86_64** (GNU `objdump`/`readelf`): checks two entry points (`SIGPROF` and `SIGSEGV`/`SIGBUS`; Mach recovery and `tl_mach_slot` are macOS-only), four registered `tl_walk_*` initial-exec TLS variables via FS-register control-flow tracking, and four indirect calls. Under glibc FORTIFY, `siglongjmp` compiles to `__longjmp_chk` (see [glibc `__longjmp_chk`](https://codebrowser.dev/glibc/glibc/sysdeps/unix/sysv/linux/x86_64/____longjmp_chk.S.html)), which is allowlisted solely as the platform runtime wrapper for normal recovery paths.
- **Linux aarch64** (GNU tools on Linux; `llvm-objdump`/`llvm-readelf`/`llvm-nm` for cross-audit on macOS without executing the binary): tracks `TPIDR_EL0`, initial-exec `TPREL` relocations (per the [Arm AArch64 ELF ABI](https://github.com/ARM-software/abi-aa/blob/2025Q4/aaelf64/aaelf64.rst)), callee-saved registers, and stack spills across control flow while rejecting dynamic `TLSDESC` resolution.
- **Windows x64**: recorded as `not-applicable` only after build verification confirms `sampler_signal.cpp` is excluded from the Windows CMake target and the PE x64 DLL compiles the JVMTI sampling path.

### Cross-Platform Build, Engine, and Verification Details

- **Maven and Gradle repository isolation.** When `VLX_MAVEN_REPO` is set, pass `-Dmaven.repo.local=<path>` to Gradle as well so `mavenLocal()` resolves against the isolated repository rather than the user's default `~/.m2` (see Gradle's [RepositoryHandler contract](https://docs.gradle.org/current/dsl/org.gradle.api.artifacts.dsl.RepositoryHandler.html)).
- **Offline Maven classpath resolution.** Invoke `org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath` with explicit group/artifact/version coordinates so offline repositories without plugin prefix metadata resolve reliably.
- **Windows long-path Git checkouts.** Set `core.longpaths=true` at the CI step level via `GIT_CONFIG_COUNT` when checking out deeply nested fixtures on Windows.
- **Windows native JDK paths.** When converting Cygwin paths via `cygpath`, append `.exe` only if the extension is not already present (preventing `javac.exe.exe`).
- **Windows RSS sampling in `EngineParallelCheck`.** On POSIX systems, `tools/EngineParallelCheck.java` samples RSS via `ps`. On Windows, it spawns a bounded PowerShell subprocess reading `Process.WorkingSet64` (refreshed every 100 ms; see [Microsoft `Process.WorkingSet64`](https://learn.microsoft.com/en-us/dotnet/api/system.diagnostics.process.workingset64?view=net-9.0)), capturing physical resident working set including private and shared pages. Optional per-round diagnostics (`ROUND`, `BOUNDARY`, `GC`, and `DominatorTree.phaseReport`) can be enabled via `-Dvlx.engine.check.diagnostics=true` (off by default).
- **OpenJ9 / Semeru PHD heap dump testing.** Point `VLX_SEMERU_HOME` to a dedicated Semeru/OpenJ9 JDK while keeping `JAVA_HOME` on the primary HotSpot JDK. On Windows, use ASCII file tags (`default`, `other-openj9`) for PHD dump filenames to avoid ANSI codepage conversion to `?`.
- **Non-default test ports.** Middleware integration containers (Redis, MongoDB, Kafka, Artemis, Cassandra) and gRPC fixtures use non-default ports (for example, `21821–21826` for broker internal ports and `VLX_GRPC_PORT=22180` for unary gRPC tests) to avoid host conflicts.
- **Call Tracer cross-platform contract.** See [Call Tracer](call-tracer.md) for cross-platform verification and compatibility requirements.
