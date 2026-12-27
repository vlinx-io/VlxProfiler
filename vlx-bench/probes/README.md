# One-Off Diagnostic Probes

These standalone programs and scripts are not part of the benchmark runner itself; they were written to answer specific OS, JVM, and signal-handling questions while choosing implementation parameters. They live in the repository so every empirical claim in benchmark reports and code comments traces back to an executable test.

| Probe | Question Answered | Conclusion |
|---|---|---|
| `lockstab.sh` | How many contending threads make the `lock` workload reproducible? | 2 threads yield ~10% dispersion whereas 4 threads can vary 2x; default set to 2 |
| `lockswitch.sh` | Which agent option caused anomalies on the `lock` workload? | Not stably reproducible; identical commands yielded opposite rankings across time windows, showing `lock` was too noisy on that host for fine comparisons |
| `altstack_probe.c` | After `siglongjmp` out of a signal handler running on `sigaltstack`, does `SS_ONSTACK` remain set, and do future signals still switch stacks? | On both macOS ARM64 and Linux x86_64: `SS_ONSTACK` is 1 inside the handler, 0 after `siglongjmp`, and subsequent signals switch normally. `RearmAltStack()` takes its early return on both platforms |
| `onstack_mech.c` | Why do both platforms behave identically above? | `SS_ONSTACK` is computed dynamically by comparing the current stack pointer against the alternate stack range rather than stored as a sticky flag on entry |
| `clockdiff.cpp` | Do `std::chrono::steady_clock` and `clock_gettime(CLOCK_MONOTONIC)` share the same epoch? | Offset by ~9.366 s on macOS (`steady_clock` uses `CLOCK_MONOTONIC_RAW`), identical on Linux. Observed effective timestamp granularity: 1 us vs ~30 ns |
| `itimer_res.c` | Does `setitimer(ITIMER_PROF)` deliver the requested sampling interval in practice? | See `docs/platform-notes.md` |
| `hang_probe.sh` | Where did the timed-out benchmark runs hang? | Repeatedly launches the suspect benchmark command and captures `/proc` thread states plus `jstack` / `gdb` on hang; see the benchmark timeout root-cause report under `vlx-bench/` |
| `interference_probe.sh` + `interference_check.py` | Does the clean-subset filter catch runs genuinely preempted by competing CPU hogs? | Periodically pins CPU hog processes onto the benchmark core set while a batch runs and checks whether filtered runs match injected interference windows |
| `machexc_probe.c` | Can a macOS thread-level Mach exception port redirect a faulting thread's PC to a recovery stub; what happens when a task-level handler is already registered; and how much overhead does it add? | Yes, and thread-level ports fire before task-level ports. Returning `KERN_SUCCESS` at task level without fixing the fault loops infinitely on the faulting instruction (root cause of an earlier hang). Cost is ~10.4 us per fault. Malformed reply `msgh_bits`, `msgh_id`, size, or non-null `msgh_local_port` cause the kernel to reject or drop the reply; see Section 9 of `docs/platform-notes.md` |
| `MachGuardCost.java` | Cross-check the Mach exception guard cost from Java | Each caught `StackOverflowError` hits the stack guard page once, but deep recursion itself takes >4 ms, burying the ~10 us round-trip in noise; trust `machexc_probe.c` instead |
| `nested_guard.c` | What happens if a profiling signal interrupts another handler's `SIGSEGV` handler? | `SIGSEGV` is blocked by the kernel while inside the outer handler, so an invalid memory read during stack unwinding triggers a **blocked synchronous fault**, causing immediate kernel termination before `siglongjmp` recovery can run. Adding the profiling signal to the `SIGSEGV` handler's `sa_mask` prevents this |
| `sigprof_pin.c` | After a single `siglongjmp` out of a `SIGPROF` handler, are future `SIGPROF` signals still distributed across worker threads? | Not on macOS ARM64 when `sigsetjmp(..., 1)` restores the signal mask: 1 of 8 equally busy threads receives 100% of subsequent signals, whereas `sigsetjmp(..., 0)` or no jump distributes signals evenly (the sole difference is `sigprocmask`). Untested on Linux |

`hang_probe.sh` and `interference_probe.sh` run on Linux only (`/proc` inspection and `taskset`), taking the repository root via `REPO`:

```bash
REPO=$HOME/vlx-profiler ./hang_probe.sh --workload=alloc --config=sample \
     --ops=7911116 --rounds=200
REPO=$HOME/vlx-profiler ./interference_probe.sh --cpu-list=0-3 --hogs=4 \
     --on=90 --off=90 --label=noise_test
python3 interference_check.py ../results/noise_test
```

`lockstab.sh` and `lockswitch.sh` contain machine-specific JDK and repo paths that must be edited when moving hosts. The six C/C++ probes have no repository dependencies:

```bash
cc  -O0 -g -o altstack_probe altstack_probe.c -lpthread && ./altstack_probe rearm
cc  -O0 -g -o onstack_mech   onstack_mech.c             && ./onstack_mech
cc  -O0 -g -o nested_guard   nested_guard.c   -lpthread && ./nested_guard && ./nested_guard fix
c++ -O2 -std=c++17 -o clockdiff clockdiff.cpp           && ./clockdiff
cc  -O1 -o itimer_res itimer_res.c                      && ./itimer_res
cc  -O2 -pthread -o sigprof_pin sigprof_pin.c && ./sigprof_pin nojump \
    && ./sigprof_pin savemask && ./sigprof_pin nomask
```

`machexc_probe.c` is macOS-only and requires generating Mach exception server stubs with `mig` first:

```bash
SDK=$(xcrun --show-sdk-path)
mig -user mach_excUser.c -server mach_excServer.c \
    -header mach_exc.h -sheader mach_excServer.h $SDK/usr/include/mach/mach_exc.defs
cc -O0 -g -I. -o machexc_probe machexc_probe.c mach_excServer.c -lpthread

./machexc_probe guard                       # advance PC to recovery stub; should exit cleanly
./machexc_probe guard fail                  # return KERN_FAILURE; should fall back to BSD signal
VLX_TASK_HANDLER=claim VLX_NOMACH=1 ./machexc_probe guard   # expected infinite retry hang
VLX_TASK_HANDLER=claim ./machexc_probe guard               # thread port wins; should survive
VLX_BENCH_ITERS=20000 ./machexc_probe bench                # measure microseconds per fault
```

`VLX_TASK_HANDLER=claim VLX_NOMACH=1` **deliberately hangs** (terminate it with `timeout`); it reproduces the exact failure mode solved by the agent's thread-level Mach exception guard.

Run all three modes of `sigprof_pin` on an idle machine (each saturates 8 cores for 6 s) and check how many worker threads received signals: `nojump` and `nomask` should report `8 / 8`, whereas `savemask` reports `1 / 8` on macOS.

Running `nested_guard` with no arguments **deliberately crashes** (exit code 139); passing `fix` should survive. Run both back to back to verify the contrast.

`altstack_probe` also accepts `norearm` to confirm the behavior does not depend on manual re-arming. It backs the crash-guard assumptions in `vlx-agent-native/src/sampler_signal.cpp`; run it first when porting to a new OS/architecture before deciding how `SA_ONSTACK` is handled.

`itimer_res` saturates one core for ~15 s; run it on an idle host so background contention does not depress observed signal delivery density.

When bringing up a new platform, run those four probes first and record the results in `docs/platform-notes.md`.

## Verifying the Signal-Handler `malloc` Deadlock Fix with `hang_probe.sh`

`hang_probe.sh` originally reproduced the "timed out and force-killed" benchmark cells, catching the same deadlock three times: a profiling signal interrupted `malloc`, and the signal handler itself called `malloc`, deadlocking on the non-reentrant allocator arena lock. The same script verifies that the fix holds.

Reference reproduction environment: Linux x86_64, 8 vCPUs, 15 GB RAM, VMware guest, OpenJDK 21, with a freshly built `$REPO/dist/libvlxagent.so`.

```bash
# 1. Build native agent and benchmark classes
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
cd $REPO && ./build.sh native && ./vlx-bench/build.sh

# 2. Run reproduction stress loop (exact command from the failing benchmark cell)
REPO=$REPO CPU_LIST=4-7 ./vlx-bench/probes/hang_probe.sh \
    --workload=alloc --config=sample --ops=7911116 \
    --rounds=300 --timeout=114 --out=$HOME/hangcheck

# Repeat on a second workload to confirm workload independence
REPO=$REPO CPU_LIST=0-3 ./vlx-bench/probes/hang_probe.sh \
    --workload=io --config=sample --ops=89268 --rounds=300 --out=$HOME/hangcheck-io
```

Each round takes ~20 s (~100 minutes for 300 rounds). Any hang writes `hang-<round>.txt` containing full native thread backtraces to the output directory; clean rounds log a single completion line.

**How many zero-hang rounds are required for statistical confidence.** Prior to the fix, the observed hang rate was 3 hangs in 91 rounds (~3.3%). With 0 observed hangs across `N` rounds, the 95% upper confidence bound on the true failure rate is `1 - 0.05^(1/N)`:

| Rounds (`N`) | 95% Upper Bound at 0 Hits |
|---|---|
| 100 | 2.95% |
| 200 | 1.49% |
| 300 | 0.99% |
| 500 | 0.60% |

100 clean rounds prove very little -- a 2.95% upper bound barely clears the pre-fix 3.3% rate. Run **at least 300 rounds** to push the upper bound below 1%.

Capturing native backtraces requires passwordless `sudo -n gdb` when Yama `ptrace_scope=1` restricts non-ancestor `ptrace`. Without `gdb`, `/proc` thread states and the 2-second CPU-tick check still distinguish a true hang from slow execution, though without native stack frames.
