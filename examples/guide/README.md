# vlx-profiler Getting Started Guide: Online Store Order Service

Created: 2026-09-15 10:50

Updated: 2026-12-31 15:52

This example is an online store order service with eight deliberate performance issues. Each issue has a single definitive root cause documented in the comments of its source file. You can trigger each scenario one by one, diagnose it with vlx-profiler first, then capture the same scenario with JProfiler to compare findings, workflow, and runtime overhead.

## 1. Prerequisites

Required environment:

- JDK 21 or later on a HotSpot JVM (Oracle JDK, OpenJDK, or GraalVM). OpenJ9 JVMs such as IBM Semeru are not supported and are skipped automatically by the scripts; if multiple JDKs are installed, you can select one via `GUIDE_JAVA_HOME`.
- Maven, to build the example application.
- A built copy of vlx-profiler. If not built yet, the scripts automatically run `./build.sh native` and `./build.sh java` on first invocation.
- JProfiler 16.2 (optional). Capturing snapshots does not require a license; opening snapshots in the JProfiler GUI or exporting views with `jpexport` requires a valid license or evaluation license.

Ports used:

| Purpose | Port | Bind Address |
|---|---|---|
| Example service | 19890 | 127.0.0.1 |
| Temporary vlx-server started by scripts (reading exception and deadlock data) | 19891 | 127.0.0.1 |
| Web console | 19893 | 127.0.0.1 |
| vlx-server launched by "Open in vlx UI" from the console | 19894 | 127.0.0.1 |

If any port is already in use, override it with `GUIDE_PORT`, `GUIDE_API_PORT`, `GUIDE_CONSOLE_PORT`, or `GUIDE_VIEWER_PORT`.

All snapshots, logs, and comparison reports are written to `~/Temp/vlx-guide/`. You can change the directory with `GUIDE_WORK`.

## 2. Example Application Architecture

The example application runs as two separate processes:

- **Service process** (`guide.ShopApp`): embedded Tomcat serving all HTTP endpoints. The profiler attaches only to this process.
- **Load client** (`guide.LoadClient`): runs in a separate JVM, repeatedly sending requests for the selected scenario, printing progress every 5 seconds, and emitting a `RESULT` summary line on completion.

Running the load generator in a separate process ensures the profiler captures only the service itself and keeps client load generation unaffected when comparing overhead.

All scripts start both processes automatically, shut down the service after the load run finishes, and let each profiler write its snapshot on exit.

## 3. Web Console

If you prefer not to memorize commands, use the web console to run scenarios from the browser. It requires only Python 3 with no extra dependencies.

```bash
cd examples/guide
./console.zsh          # Start and open http://127.0.0.1:19893 in your browser
./console.zsh --open   # Start and automatically open the browser
```

The console has four top-level pages, each with its own URL that can be bookmarked or opened directly:

| Page | URL | Purpose |
|---|---|---|
| Scenarios | `/scenarios` | Matrix of 9 scenarios × 2 tools; click "Run" to capture and view the latest status and throughput for each cell |
| Scenario Details | `/scenarios/<scenario>` | Side-by-side comparison of the latest vlx and JProfiler results, with expected findings and source code |
| Run History | `/runs`, `/runs/<id>` | List of all runs; the detail page streams live output and lets you cancel, re-run, or open snapshots in the vlx UI or JProfiler |
| Verification | `/verify` | Select scenarios and run `verify.zsh`, displaying pass/fail status for each assertion |
| Overhead Comparison | `/compare` | Select scenarios and round count to run `compare-overhead.zsh`, visualizing throughput and overhead across all three configurations |

Because all runs share the example service port, only one job executes at a time while others wait in the queue. Run history is stored under `~/Temp/vlx-guide/console/jobs/` and persists across console restarts.

## 4. Five-Minute Quick Start: Finding a CPU Hot Spot

Walk through the `cpu` scenario end to end.

### 1. Capture with vlx

```bash
cd examples/guide
./run-vlx.zsh cpu
```

The script runs for 30 seconds and prints CPU Hot Spots in the terminal. The Hot Spots table is sorted by **Self Time**—time spent executing the method itself, excluding methods it calls. At the top you should see several internal `java.util.regex.Pattern` methods performing regular-expression compilation.

The Hot Spots table alone does not show who is repeatedly compiling regexes. For that, inspect the Call Tree, which expands by **Total Time** (including all callees). Open the snapshot in the browser:

```bash
java -jar ../../dist/vlx-server.jar --open ~/Temp/vlx-guide/vlx-cpu.vlxsnap
```

Inspect these pages in order (`s1` is the session ID; use the ID shown in your address bar):

- `/s/s1/cpu/hotspots`: Hot Spots. Expand a `java.util.regex.Pattern` row to see its callers.
- `/s/s1/cpu/tree`: Call Tree. Expand from the `/price` endpoint; `guide.PriceCalculator.total` accounts for more than half of total time.
- `/s/s1/cpu/flame`: Flame Graph. The widest call path highlights the bottleneck immediately.

Conclusion: `PriceCalculator.total` calls `Pattern.compile` on every loop iteration. See `totalFixed` in the source file for the fix.

### 2. Capture the Same Scenario with JProfiler

```bash
./run-jprofiler.zsh cpu
```

The script uses JProfiler offline profiling for 30 seconds and writes `~/Temp/vlx-guide/jp-cpu.jps`. Open it in JProfiler via File → Open Snapshot, check CPU views → Hot spots, then switch to Call tree and expand along `PriceCalculator.total`.

Both tools should point to the exact same issue. See Section 8 for detailed differences.

## 5. The Eight Scenarios

Each scenario triggers a single isolated issue. The `all` scenario triggers all seven issues except deadlock simultaneously, demonstrating how each profiler handles mixed problems.

| Scenario | Planted Issue | Source File |
|---|---|---|
| `cpu` | Price calculation recompiles a regular expression on every loop iteration | `PriceCalculator.java` |
| `leak` | Session cache inserts entries without eviction, causing unbounded heap growth | `SessionCache.java` |
| `lock` | Inventory deduction uses a single global lock and sleeps while holding it | `Inventory.java` |
| `deadlock` | Two opposing transfers acquire locks in opposite orders and wait on each other | `TransferService.java` |
| `nplusone` | Order report queries the order list, then queries the customer once per row | `OrderRepository.java` |
| `exceptions` | Quantity parsing relies on exceptions for normal control flow | `QuantityParser.java` |
| `gc` | Report export allocates large volumes of short-lived temporary objects | `ReportExporter.java` |
| `starvation` | Tasks on a thread pool submit subtasks to the same pool and block waiting for results | `OrderPipeline.java` |
| `all` | All seven issues except deadlock running concurrently | — |

Below is where to look in each tool. The vlx page paths omit the leading `/s/<session>` prefix.

### cpu: CPU Hot Spot

- vlx: `./run-vlx.zsh cpu`. Pages: `cpu/hotspots`, `cpu/tree`, `cpu/flame`.
- JProfiler: `./run-jprofiler.zsh cpu`. Views: CPU views → Hot spots, Call tree.
- Expected finding: top Hot Spots are `java.util.regex.Pattern` methods called from `PriceCalculator.total`.

### leak: Memory Leak

- vlx: `./run-vlx.zsh leak`. Terminal prints the top classes and objects in the heap. Pages: `heap/dominators` (Dominator Tree), `heap/classes` (Class Histogram), `heap/walker` (Heap Walker).
- JProfiler: `./run-jprofiler.zsh leak`. The script instructs the service to also write `jp-leak.hprof` before exit; open it in JProfiler and check Heap walker → Biggest objects.
- Expected finding: the instance count of `guide.SessionCache$Session` matches the login count, and `byte[]` consumes most of the heap. The object with the largest Retained Size is the `SessionCache` class object, because the leaking map is stored in a static field.

### lock: Lock Contention

- vlx: `./run-vlx.zsh lock`. Terminal prints the `vprof diagnose` findings. Page: `monitors`.
- JProfiler: JProfiler's inline offline profiling options do not include monitor recording, so this scenario uses GUI attach. Run `./run-jprofiler.zsh lock` and follow the on-screen instructions: choose Quick Attach, select the service process, enable Monitor recording, and inspect Monitors & locks → Locking history graph and Monitor usage statistics.
- Expected finding: a single `java.lang.Class` lock (the `Inventory` class object) blocks almost all request threads at `Inventory.reserve`.

### deadlock: Deadlock

- vlx: `./run-vlx.zsh deadlock`. Terminal prints the detected deadlock cycle. Pages: `monitors`, `threads/dumps`.
- JProfiler: also requires GUI attach. Run `./run-jprofiler.zsh deadlock`, attach, and inspect Monitors & locks → Current locking graph.
- Expected finding: two request threads each hold one `TransferService$Account` lock while waiting for the other, both stopped in `TransferService.transfer`. After deadlock occurs, unrelated `/ping` requests continue to succeed.

### nplusone: N+1 Queries

- vlx: `./run-vlx.zsh nplusone`. Attaches the Java agent as well to enable the JDBC and HTTP Probes. Terminal prints the `vprof diagnose` findings. Page: `probes`.
- JProfiler: `./run-jprofiler.zsh nplusone`. Views: Databases → JDBC → Hot spots; JEE & Probes → HTTP server.
- Expected finding: `select name from customer where id = ?` executes 50 times per `/orders/report` request.

### exceptions: Excessive Exceptions

- vlx: `./run-vlx.zsh exceptions`. Terminal prints the top exception throw sites. Page: `exceptions`.
- JProfiler: `./run-jprofiler.zsh exceptions`. View: JVM probes → Exceptions.
- Expected finding: `java.lang.NumberFormatException` is thrown from `Integer.parseInt` at a rate proportional to the request count.

### gc: GC Pressure

- vlx: `./run-vlx.zsh gc`. Runs the service with a small 128 MB heap. Terminal prints the `vprof diagnose` findings. Pages: `gc`, `memory/hotspots`.
- JProfiler: `./run-jprofiler.zsh gc`. Views: JVM probes → Garbage collector; Live memory → Allocation hot spots.
- Expected finding: GC pause time accounts for a high fraction of capture duration, and allocation Hot Spots point to `ReportExporter.export`.

### starvation: Thread Pool Starvation

- vlx: `./run-vlx.zsh starvation`. Configures a trigger that captures a Thread Dump every 2 seconds (starvation detection requires multiple dumps). Terminal prints the `vprof diagnose` findings. Pages: `threads`, `threads/dumps`.
- JProfiler: `./run-jprofiler.zsh starvation`. View: Threads → Thread history, checking the state of `order-pool` threads.
- Expected finding: both `order-pool` threads are stuck waiting at `FutureTask.get`, and request throughput drops to near zero.

## 6. Running Manually Without Scripts

You can break down what the scripts do into individual commands to experiment with custom options. Using the `nplusone` scenario with vlx as an example:

```bash
# Terminal 1: start the service with vlx attached
java -agentpath:../../dist/libvlxagent.dylib=cpu=true,output=$HOME/Temp/vlx-guide/manual.vlxsnap \
     -javaagent:../../dist/vlx-agent.jar=probes=jdbc:http \
     -jar target/guide-shop.jar

# Terminal 2: generate load for 30 seconds, then shut down the service
java -cp target/guide-shop.jar guide.LoadClient --scenario nplusone --seconds 30 --shutdown

# Analyze
../../dist/vprof diagnose ~/Temp/vlx-guide/manual.vlxsnap
```

To use JProfiler instead, replace the agent flags in Terminal 1 with:

```bash
-agentpath:/Applications/JProfiler.app/Contents/Resources/app/bin/macos/libjprofilerti.jnilib=offline,snapshot=$HOME/Temp/vlx-guide/manual.jps,recording=cpu:jdbc:http_server
```

On Linux, the vlx agent library is `libvlxagent.so` and JProfiler's library is `bin/linux-x64/libjprofilerti.so` inside the JProfiler installation directory.

The complete option tables for every scenario live at the top of `lib.zsh`.

## 7. Automated Verification and Overhead Comparison

### Automated Verification

```bash
./verify.zsh                  # All scenarios, 25 seconds each
./verify.zsh cpu nplusone     # Verify specific scenarios only
```

The script profiles each scenario with vlx, checks whether the analysis identifies the planted issue, and prints a verdict for each assertion. When JProfiler is installed, it also captures the same scenarios with JProfiler, verifies that each snapshot was generated, and checks Hot Spots content if a valid license is present.

### Overhead Comparison

```bash
./compare-overhead.zsh                                 # cpu and nplusone, 3 rounds each
./compare-overhead.zsh cpu nplusone exceptions gc --rounds 5
```

The script interleaves three configurations on the same machine: baseline (no profiler), vlx, and JProfiler. It takes the median steady-state throughput (after the first 10 seconds of warmup) across rounds and writes a Markdown report table.

Both tools enable only the recording features required for each scenario: CPU sampling for `cpu`, adding JDBC and HTTP Probes for `nplusone`, exception recording for `exceptions`, and allocation recording for `gc`.

Background load on the machine directly affects throughput. Numbers are only comparable across the three columns of the same run; do not mix numbers collected on different machines or at different times.

## 8. Comparison Summary

The results below were measured on 2026-09-15 on a 10-core Apple M5 (macOS) running OpenJDK 21.0.10 and JProfiler 16.2.0.

### Issue Detection: vlx Identified Every Planted Issue Across All 9 Scenarios

Running `verify.zsh` for 30 seconds per scenario passed all 26 vlx assertions:

| Scenario | vlx Findings |
|---|---|
| cpu | `java.util.regex.Pattern` appears in the top 6 Hot Spots; `PriceCalculator.total` is present in the Call Tree |
| leak | Heap contains 39,909 `SessionCache$Session` instances matching 39,893 login requests |
| lock | `diagnose` reports lock contention with call site `Inventory.reserve` |
| deadlock | Detects 1 deadlock cycle: 2 threads and 2 `TransferService$Account` locks |
| nplusone | `diagnose` reports N+1 queries, identifying the per-row customer SQL query and attributing it to `/orders/report` |
| exceptions | Top throw site is `NumberFormatException` thrown from `Integer.parseInt` |
| gc | `diagnose` reports GC pressure |
| starvation | `diagnose` reports thread pool starvation naming `order-pool` |
| all | `diagnose --heap` simultaneously reports lock contention, N+1 queries, thread pool starvation, and Leak Suspects |

JProfiler produced `.jps` snapshots for all seven scenarios that support offline recording. Because the JProfiler license on that test machine had expired, `jpexport` could not export views, so JProfiler snapshot contents were not automatically checked and should be opened in the GUI on a licensed machine.

### Workflow Differences

- **Diagnostic output**: `vprof diagnose` reports findings directly (issue category, method, SQL statement, HTTP endpoint); JProfiler provides interactive views from which you interpret Hot Spots, Call Tree, and probe data manually.
- **Monitors and deadlocks**: JProfiler's inline offline options do not include monitor recording, so `lock` and `deadlock` require attaching via the JProfiler GUI; vlx captures lock contention and deadlock cycles offline with `locks=true`.
- **CLI export**: vlx CLI analysis requires no license; both `jpexport` and the JProfiler GUI require an active license.
- **CPU Hot Spots on macOS**: vlx's default signal-based sampler on macOS can rank syscalls such as `SocketDispatcher.write0` artificially high (around half of samples in the `cpu` scenario), pushing `Pattern` methods below it. Switching to `sampler=jvmti` aligns Hot Spots ordering with actual CPU usage.
- **JDK compatibility**: Oracle GraalVM 21.0.10 combined with JProfiler allocation recording crashed on startup when max heap was 256 MB or less, whereas the same flags worked on OpenJDK 21.0.10. The scripts therefore prefer non-GraalVM HotSpot JDKs.

### Runtime Overhead

`compare-overhead.zsh` across four scenarios (3 rounds per configuration, 40 seconds per round, median steady-state throughput):

| Scenario | Enabled Recordings | Baseline (req/s) | vlx (req/s) | JProfiler (req/s) | vlx Overhead | JProfiler Overhead |
|---|---|---:|---:|---:|---:|---:|
| cpu | CPU sampling | 10198 | 9593 | 9198 | 5.9% | 9.8% |
| nplusone | CPU sampling + JDBC & HTTP probes | 37760 | 6875 | 8060 | 81.8% | 78.7% |
| exceptions | CPU sampling + exception recording | 71598 | 7505 | 6404 | 89.5% | 91.1% |
| gc | CPU sampling + allocation recording | 1072 | 1034 | 192 | 3.5% | 82.1% |

Three caveats when interpreting this table:

- During the benchmark, system load from other processes was between 23 and 29 on a 10-core machine, causing roughly 10% run-to-run variance in `cpu`. The gap between the two tools on the `cpu` row falls within noise and does not establish which has lower overhead.
- Both `nplusone` and `exceptions` are extremely lightweight endpoints (tens of thousands of requests per second), executing 51 SQL queries or throwing 30 exceptions per request, which amplifies per-event recording cost as a percentage. Both profilers show very similar, stable overhead across all three rounds.
- The `gc` row shows the largest divergence: with allocation recording enabled, JProfiler stayed between 192 and 197 req/s across all three rounds, while vlx remained close to baseline (one round at 530 req/s, the other two above 1,030 req/s). The root cause of JProfiler's higher overhead here was not investigated further.

For more reliable overhead measurements, re-run `compare-overhead.zsh` on an idle machine with more rounds.
