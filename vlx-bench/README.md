# vlx-bench

Measures how much the profiler agent slows down a target JVM. Runs six single-dimension workloads across multiple collector configurations and reports full latency/throughput distributions rather than a single point estimate.

## Running the Benchmark

Prerequisite: build the native agent library (and Java agent jar when benchmarking Probes) from the repository root first.

```bash
export JAVA_HOME=/opt/homebrew/Cellar/openjdk@21/21.0.10/libexec/openjdk.jdk/Contents/Home
./build.sh native
```

Then run:

```bash
./vlx-bench/run.sh                    # smoke profile (~10 min), verifies end-to-end plumbing
./vlx-bench/run.sh --profile=full     # full profile (~55 min), use this for report numbers
```

If the host is currently busy, let the watcher wait for an idle window before starting:

```bash
# Wait until 1-min load average stays below 3 across 5 consecutive checks (up to 120 min), then run
./vlx-bench/wait-quiet-and-run.sh 3 5 120 --profile=full
```

After every batch finishes, always run the clean-subset analyzer to verify whether the batch is trustworthy:

```bash
python3 vlx-bench/driver/clean_view.py vlx-bench/results/<batch_label>
```

Outputs are written under `vlx-bench/results/<batch_label>/`:

| File | Contents |
|---|---|
| `raw/<workload>-<config>-fork<n>.json` | Raw per-fork data including every iteration's elapsed time |
| `summary.json` | Aggregated distributions, pre/post host state, and calibration commands |
| `summary.md` | Markdown tables of the same summary, ready to paste into reports |

## Six Workloads

Each workload stresses a single dimension. Mixed targets such as `examples/DemoApp.java` are useful for functional smoke tests, but unsuitable for attributing overhead to specific collectors.

| Workload | What It Stresses | Relevance to the Agent |
|---|---|---|
| `cpu` | Single-threaded integer math loop with zero allocations or memory traffic | No safepoints inside the hot loop; isolates pure signal-interruption and stack-unwinding cost |
| `alloc` | Tight loop allocating 16-512 byte small arrays | Exercises JVMTI `SampledObjectAlloc` callbacks |
| `io` | 4 KB positioned reads and writes over a 64 MB file | Threads spend significant time in kernel mode, exercising native/syscall unwind paths |
| `lock` | Multiple threads contending on a single `synchronized` monitor | Exercises JVMTI `MonitorContendedEnter` / `MonitorContendedEntered` events |
| `threads` | 256 platform threads computing in parallel | Signal-sampling overhead scales with active thread count; invisible on single-threaded workloads |
| `jdbc` | Primary-key point queries against an in-memory H2 database | **The only workload that triggers JDBC Probes** (one SQL query = one probe event) |

`jdbc` was added on 2026-08-28 because none of the original five workloads execute SQL: Probes remained completely silent on them (+0.17% on `cpu`, indistinguishable from 0%), hiding any probe performance regression.

`jdbc` loads H2 from the local Maven repository (`~/.m2/repository`). If the H2 jar is absent, the driver fails fast before starting rather than wasting an hour producing meaningless numbers.

## Configurations

Option keys follow `vlx-agent-native/src/options.cpp`.

| Config | Agent Options |
|---|---|
| `baseline` | No agent attached |
| `sample` | `cpu=true,alloc=false,locks=false,telemetry=false,heap=false` |
| `sample_alloc` | `cpu=true,alloc=true,locks=false,telemetry=false,heap=false` |
| `full` | `cpu=true,alloc=true,locks=true,telemetry=true,heap=false` |

An additional `probe` configuration attaches **both** agents simultaneously: the native agent records probe events while the Java agent performs bytecode instrumentation.

| Config | Agent Options |
|---|---|
| `probe` | `-agentpath:...=cpu=true,...,probes=true` plus `-javaagent:dist/vlx-agent.jar=probes=jdbc` |

Stack depth uses the default 32 frames to reflect out-of-the-box user behavior. **Both halves must be attached together**: omitting either half silences Probes completely and produces a misleading 0% overhead reading, so the driver verifies `dist/vlx-agent.jar` up front.

Three A/A null-control cells exist specifically to measure the host noise floor (disabled by default; enable via `--configs`):

| Config | Purpose |
|---|---|
| `baseline_b` | Identical to `baseline` (no agent attached) |
| `sample_b` | Identical to `sample` (same agent options) |
| `probe_b` | Identical to `probe` (both agents attached with identical options) |

Their true delta against their twin is 0 by definition; whatever deviation is measured establishes the noise floor (see "Measuring the Noise Floor" below).

At runtime the driver appends `output=<scratch_snapshot_path>,log=warn` to `-agentpath`. `output=` is mandatory because the agent refuses to start if neither a file output nor a live server is configured.

**Note**: Do not pass `mode=sample` unless testing bytecode instrumentation (`mode=instrument`); double-check supported keys in `options.cpp`.

`full` deliberately keeps `heap=false`. Exit-time heap dumping is a one-shot shutdown pause rather than steady-state throughput overhead; mixing it into iteration timings would misrepresent runtime overhead. Measure snapshot capture separately with `inspection_overhead.sh`.

## Methodology

Every rule below is required for defensible benchmark conclusions:

**Calibrate workload operations once without the agent and share across all configs.** Calibration determines how many operations constitute one target-duration iteration in an uninstrumented JVM. Every configuration then executes that exact operation count. Per-config calibration would silently assign less work to slower configs and hide agent overhead.

**Multiple JVM forks with per-fork warmup.** JIT compilation, GC heap sizing, and code-cache layout vary across JVM processes; single-JVM runs severely understate variance. Warmup iterations are discarded and latency histograms are reset before measurement begins.

**Randomly interleave configs within each workload group, without interleaving across workloads.** Host state drifts over time. Running all `baseline` forks before `sample` would dump drift onto one config. Shuffling config order per fork with a fixed seed averages drift out, while grouping by workload keeps compared configs within ~1 minute of one another instead of ~15 minutes apart. Empirical A/A comparison (`cpu`, `alloc`, `io` in one batch on the same host):

| Execution Order | `cpu` | `alloc` | `io` |
|---|---|---|---|
| Fully interleaved across workloads | 2.29 pp | 4.16 pp (point -2.63%, 95% CI entirely < 0) | 2.31 pp |
| Grouped by workload | 1.97 pp | 2.58 pp (point -1.05%, 95% CI spans 0) | 1.28 pp |

Grouping eliminated the systematic drift bias on `alloc` (though VM batch-to-batch noise can still reach several percentage points on shared hypervisors).

**Report distributions, not means.** A single outlier skews the mean. Summaries report min, p50, p90, p99, max, and standard deviation.

**Bootstrap 95% confidence intervals on median ratios.** A bare "+1.3% slower" point estimate cannot distinguish overhead from jitter. When a 2,000-resample 95% CI spans 0%, report honestly that the batch cannot resolve a difference.

**Record pre/post host state.** Load average, available memory, thermal state, CPU governor, and top CPU processes before and after the batch are saved in `summary.json` so contaminated runs on busy hosts can be identified post-hoc.

**Void any run spanning system sleep or reboot.** System sleep advances wall-clock time while monotonic and CPU clocks pause, making a normal iteration look like a half-hour stall. Three independent checks guard against this: driver wall-vs-monotonic delta, driver uptime-vs-boot-epoch check, and per-iteration `nanoTime` vs `currentTimeMillis` inside Java.

**Isolate single-cell crashes instead of aborting the batch.** Non-zero exits void only the failing fork, recording its exit code / signal and stderr tail while continuing the remaining matrix.

**Capture hang diagnostics before killing timed-out processes.** Before force-killing a timed-out fork, the driver records whether the result JSON already exists (exists = hung during JVM shutdown; absent = hung mid-measurement), current load average, 2-second CPU progress delta, per-thread `/proc` kernel states, `jstack`, and `gdb` native thread stacks. Timeout reasons state only observed facts, never hardcoded bug guesses (see the 2026-08-21 benchmark criteria revision and timeout root-cause report).

## Evaluating Whether a Batch Is Usable

Never read raw overhead percentages before running the clean-subset check:

```bash
python3 vlx-bench/driver/clean_view.py vlx-bench/results/<batch_label>
```

It performs four checks:

**1. Filter out CPU-preempted forks within each cell.** On shared hosts, unrelated processes preempting CPUs slow target runs down one-directionally. Any fork whose CPU-s/wall-s ratio drops below 95% of the **same cell's** (same workload + config) best fork is excluded. Keeping the reference strictly intra-cell is critical: cross-config normalization previously voided all 240 samples of `lock` + `full` (ratio 1.33 vs baseline 1.98), misclassifying genuine monitor-contention blocking caused by lock profiling as external CPU theft.

**2. Report minimum-iteration overhead alongside clean-subset p50.** Because external interference only adds delay, per-config minimum iteration time is naturally interference-resistant. Trust conclusions when both views agree.

**3. Cross-config context-switch diagnosis (explanatory only, never voids runs).** Explains why a cell's CPU-s/wall-s ratio dropped below baseline using `/usr/bin/time` context switches: **involuntary** switches indicate external CPU preemption, whereas **voluntary** switches indicate threads blocking themselves on locks or I/O. Note that these two columns are reliable **only on Linux** (macOS `getrusage` reports 0 voluntary switches on multi-threaded JVMs and inflates involuntary counts), and the signal is asymmetric: a spike in voluntary switches strongly confirms self-blocking, whereas long CFS time slices can mask moderate CPU contention from involuntary switch rates.

**4. Monotonicity self-check and A/A null controls.** Because `full` is a superset of `sample_alloc`, which is a superset of `sample`, overhead should be non-decreasing across tiers; inversions reveal unresolved noise. However, do not use inversion magnitude as a formal noise-floor bound (it is the difference of two noisy realizations and overestimates by ~2x); use explicit A/A null controls (`baseline_b`, `sample_b`) instead.

Three criteria for accepting a batch as a baseline: tight intra-cell CPU-s/wall-s ratios, intra-cell per-fork median max/min ratio <= 1.25x, and passing monotonicity checks.

**Blind spot to remember:** If a steady external load slows the **entire batch** uniformly, `baseline` slows down by the same factor and all relative checks look normal. Always inspect `summary.json` pre/post load averages and top processes.

## When and Against Whom to Compare

**Compare side by side on demand rather than gating every commit in CI.** There is no per-commit CI gate or static pass/fail threshold table: VM frequency scaling on shared hypervisors shifts absolute baselines by several percent across days, and chasing "1.8% vs 2.2% on this commit" is rarely useful.

The question worth answering is: **on identical workloads, how much slowdown does vlx impose compared with JProfiler?** Enable the `other` configuration and pass the external profiler's JVM flags via `VLX_BENCH_OTHER_AGENT`:

```bash
export VLX_BENCH_OTHER_AGENT='-agentpath:/opt/jprofiler/bin/linux-x64/libjprofilerti.so=offline,id=1,config=/path/jprofiler_config.xml'
./vlx-bench/run.sh --profile=full --configs=baseline,sample,other
```

Match JProfiler's offline configuration (`offline`) to `sample` (CPU sampling only, matching sampling interval, allocation recording disabled) so both tools do equivalent work. Running `baseline`, `sample`, and `other` interleaved in the same batch on the same host ensures any host frequency drift lands evenly across all three cells in `summary.md`.

## Probes, Instrumentation, and Inspections Overhead

`probe` can run inside `run_bench.py` via `--configs`, and four standalone scripts measure specialized collection paths:

```bash
./vlx-bench/probe_overhead.sh                      # JDBC Probes across stack depths on real SQL
./vlx-bench/bootprobe_overhead.sh                  # Bootstrap-layer file Probes + startup cost
./vlx-bench/instrument_overhead.sh                 # Bytecode instrumentation + Method Filters savings
./vlx-bench/inspection_overhead.sh 5 inspection    # Heap Inspections capture & analysis cost (~200 MB)
./vlx-bench/inspection_overhead.sh 11 bigheap      # Heap Inspections on a larger ~1.5 GB heap
```

`inspection_overhead.sh` reports two separate figures because they affect different phases: **extra milliseconds during snapshot capture** (application paused during heap walk) and **extra milliseconds on the analysis server** (opening snapshot sections 21/22 and running five Inspections post-run), each paired with an A/A null control.

Key empirical findings (from the 2026-08-28 Probes & Inspections overhead report): JDBC Probes add ~315-344 ns per SQL query; `heap.primitives=true` adds ~15 ms during snapshot capture on `InspectionDemo`, scaling with primitive array and `String` counts rather than total heap byte size.

## Measuring the Noise Floor

**Use A/A null controls (`baseline_b`, `sample_b`), not monotonicity inversions.** Running `baseline_b` alongside `baseline` executes the exact same command twice (expected delta = 0); the larger absolute endpoint of the 95% confidence interval establishes the host's noise floor on that workload:

```bash
./vlx-bench/run.sh --profile=full --cpu-list=4-7 \
    --configs=baseline,baseline_b,sample,sample_b --workloads=threads --label=aa_threads
python3 vlx-bench/driver/clean_view.py vlx-bench/results/aa_threads
```

Unlike a single monotonicity inversion (which fluctuates randomly from run to run and previously overstated `threads` noise at 2.47 pp vs the true 1.16 pp A/A bound), A/A controls give a calibrated confidence bound.

## Known Platform Limitations

- **`lock` workload noise grows with contending thread count.** A/A testing measured 1.79 pp at 2 threads, 6.10 pp at 4 threads, and 7.57 pp at 8 threads due to unfair `synchronized` handoff under OS scheduling. At 2 threads (the minimum for genuine contention), use `lock` only to measure large effects such as enabling Monitor profiling, not sub-percent deltas.
- **No CPU pinning on macOS.** macOS lacks `taskset` or `cpuset`, allowing the scheduler to migrate threads between performance and efficiency cores on Apple Silicon.
- **No frequency locking on macOS.** Without `cpupower`, thermal throttling mid-batch cannot be disabled (interleaving mitigates bias but cannot eliminate variance).
- **No isolation from background daemons** on shared workstations.

On Linux, all three have direct solutions (`taskset` / `cgroup cpuset`, `cpupower frequency-set`, and `isolcpus`), so authoritative baselines should always be established on dedicated Linux hosts.

## Maven Integration

`vlx-bench` is part of the root Maven reactor so `mvn package` compiles its Java sources during everyday builds, catching API or compilation breakage immediately.

**Benchmarks never execute during `mvn test`.** `maven.test.skip` is set to `true` so default builds never incur multi-minute benchmark runs. To trigger a run via Maven, activate the `bench` profile explicitly:

```bash
mvn -Pbench verify -pl vlx-bench                          # smoke profile
mvn -Pbench verify -pl vlx-bench -Dbench.args=--profile=full
```

This delegates directly to `./vlx-bench/run.sh`.

## Directory Layout

```
vlx-bench/
├── build.sh                             Compile benchmark Java sources
├── run.sh                               Compile + run benchmark matrix
├── wait-quiet-and-run.sh                Wait for low host load before running
├── probe_overhead.sh                    Standalone JDBC Probes overhead by stack depth
├── bootprobe_overhead.sh                Standalone bootstrap Probes & startup overhead
├── instrument_overhead.sh               Standalone bytecode instrumentation & Method Filters overhead
├── inspection_overhead.sh               Standalone Inspections capture & server analysis overhead
├── driver/run_bench.py                  Driver: calibration, scheduling, aggregation, voiding
├── driver/clean_view.py                 Clean-subset filtering, A/A noise floor & monotonicity checks
├── driver/inspection_analysis_cost.py   Server-side Inspections timing helper
├── pom.xml                              Maven reactor integration (compile only by default)
├── src/main/java/io/vlx/bench/          Six workloads and timing harness
├── probes/                              One-off OS/JVM diagnostic probes (see probes/README.md)
└── results/<batch_label>/               Run outputs (ignored by git)
```
