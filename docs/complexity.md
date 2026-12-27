# Method Input Scale and Duration Analysis (Complexity Analysis)

Complexity recording pairs each invocation's input scale `n` with its wall-clock duration for selected methods, allowing the backend to bucket, fit, and export empirical scaling curves. It is independent of both CPU sampling and aggregated instrumentation switches. Empirical curve fitting describes behavior over the observed range and cannot prove asymptotic algorithm complexity; JIT compilation, GC, scheduling, blocking/waiting, and instrumentation overhead all influence measurements.

## Capture

Attach matching versions of both the native agent and the Java agent to the target JVM and connect to the profiling server. Use the server ports configured for your environment rather than copying example ports as defaults for another service. Pass the authentication token via a permission-restricted file:

```sh
java -agentpath:<native-agent-abs-path>=cpu=false,mode=sample,server=<host:agent-port>,token=@<token-file> \
  -javaagent:<java-agent-jar-abs-path> -jar <application.jar>
```

At `/s/:id/cpu/complexity`, select or create a method configuration specifying the fully qualified class name, method name, JVM descriptor, and scale expression. The descriptor distinguishes overloads—for example, `work(int)` is `(I)V` and `work(long)` is `(J)V`—and the return type must also match. Parameter indices start at `p0`, excluding `this`, and do not require debug symbols. Before enabling a configuration, the backend compiles and validates the rule and requests class retransformation on the target JVM.

Common scale expressions:

| Parameter | Expression | Behavior |
| --- | --- | --- |
| Explicit integer (`int`, `long`, etc.) | `p0` | Non-negative integer scale |
| Array or `String` | `length(p0)` | Outer array length or UTF-16 code unit length |
| `Collection` or `Map` | `size(p0)` | Public `size()` without iterating elements |
| Multiple parameters | `p0 + length(p1)` | Exact `int64` integer arithmetic |
| Explicit constants or combinations | `max(1, p0 / 2)` | Division must be exact; supports `min`/`max`, parentheses, and `+ - * / %` |

Numeric rules accept `Byte`, `Short`, `Integer`, `Long`, finite integral `Float`/`Double`, and `BigInteger`/`BigDecimal` values representable exactly as `int64`. `null`, wrong types, negative results, fractional values, non-finite values, overflow, or division by zero increment extraction failures without substituting zero and never alter application return values or exceptions. Expressions do not support field access, arbitrary method calls, scripting, or reflection. Rules are capped at 512 characters, 128 AST nodes, and 32 levels of nesting. Constructors, class initializers, `native`, and `abstract` methods are not supported.

A configuration's coverage status must be `OK:<count>`, `OK:observed`, or `NOT_LOADED` to be enabled. `NOT_LOADED` means instrumentation will apply when the target class loads later. Uncovered methods, unmodifiable classes, retransformation failures, or metadata capacity errors return explicit errors and retain the configuration in a non-capturing state until refreshed and corrected. A successful HTTP configuration submission does not by itself guarantee active capture.

## Lifecycle, Versioning, and Capacity

`start` preserves existing samples; `stop` keeps completed invocations, discards in-flight invocations, and increments the audit counter. `clear` always increments the capture generation, clears samples and historical versions in the current window, and preserves current configurations and the recording toggle. Configuration updates use optimistic concurrency via `expectedVersion`; invocations already entered before an update settle under their entry version. Each level of recursion is recorded individually, and normal vs. exceptional exits are flagged explicitly. Analysis is always scoped to a single configuration version and never mixes different scale rules.

By default, the first 8,192 completed per-invocation samples are retained (configurable from 1 to 65,536). Once full, new samples are dropped while sequence numbers, `dropped`, and exception counts continue incrementing—no unaudited merging occurs. Each real record has `weight=1` and stores only numeric measurements plus method/configuration metadata, never application arguments, object references, or `ClassLoader` instances. Limits allow up to 256 active and historical configuration versions, 4,096 method catalog entries (up to 16 MiB encoded method metadata), 65,536 in-flight invocations, and 32 MiB total payload size. Recording must be stopped and cleared before changing sample capacity.

`status` reports `attempted`, `accepted`, `dropped`, `extractionFailures`, `exceptionalCalls`, `discardedInFlight`, and `inFlight` separately. `clear` resets window counters while preserving cumulative `discardedInFlight` for auditability. Drops and extraction failures indicate observation gaps and should be considered when interpreting fits.

## Bucketing and Curve Fitting

The backend evaluates six candidate models—constant, `ln(n)`, `n`, `n ln(n)`, `n²`, and `n³`—using `durationNanos = interceptNanos + coefficient * basis(n)`. The domain for `ln(n)` and `n ln(n)` is `n >= 1`; all other models accept `n >= 0`. Candidate sets, domains, units, default selections, and constraints are served from the `catalog` endpoint.

Display bucket width defaults to `1` with at most 4,096 buckets; exceeding the bucket cap requires explicitly increasing the bucket width. Each bucket reports its range, weighted count, mean/min/max duration, and population standard deviation. Bucket min/max durations come directly from raw `int64` nanoseconds and are returned as exact decimal strings; mean, standard deviation, and fit parameters are approximate floating-point statistics. Curve fitting operates directly on per-invocation samples and weights, so changing the display bucket width never changes the fitted models. Exceptional invocations are excluded by default and can be included explicitly, with the excluded count reported separately.

Fit results report intercept, coefficient, `R²`, `RMSE`, residual sum of squares, sample count, distinct `n` count, and observed scale range. Fewer than 3 samples, identical `n` across all samples, all-zero durations, out-of-domain inputs, degenerate features, or non-finite intermediate values produce explicit inability-to-fit reasons. Constant responses report `R²` as `null`; the general constant baseline is `0`; negative `R²` is preserved verbatim to indicate a fit worse than the mean baseline. `null` must never be treated as zero or a perfect score. Real JVM measurements contain noise, so small sample sets are not guaranteed to select a specific winning model.

## API and Offline CLI

The API base path is `/api/sessions/{id}/complexity`; reads use `status`, `catalog`, `configs`, `samples`, `analysis`, `buckets`, and `export`, while configuration and lifecycle changes use non-GET endpoints. Example creation request:

```json
{"className":"example.Work","methodName":"run","descriptor":"([I)V","scaleExpression":"length(p0)","expectedVersion":"0"}
```

Updates and deletions must pass the current version as a decimal string in `expectedVersion`. `samples` requires `configId` and optionally accepts `version`, `generation`, `windowSequence`, `after`, `limit`, `sort`/`order`, `includeExceptional`, and `minN`/`maxN`; `analysis` additionally accepts `bucketWidth`. Clearing increments `generation`; queries carrying a stale `generation` return `409` and must reset their cursor. Successful control responses return `confirmed=true`, while the updated full window arrives asynchronously—refresh `status` afterward to verify.

```sh
java -jar <vlx-cli.jar> complexity <snapshot.vlxsnap> --json
java -jar <vlx-cli.jar> complexity <snapshot.vlxsnap> --method 1 --version 2 --bucket-width 8 --json
```

When no method is selected, all retained versions are exported. `--config` is an alias for `--method`; `--include-exceptional` explicitly includes exceptional calls. The CLI always outputs machine-readable JSON, sharing the same analysis and serialization code as the HTTP API. `int64` fields are decimal strings, `double` fields are finite numbers or `null`, durations are in `ns`, and residual sums of squares are in `ns²`. Charts encountering scale or nanosecond values above `2^53` display a precision warning while preserving exact integer labels.

After saving a live window, reopened snapshots and the CLI recompute analysis offline. Snapshots are read-only; legacy snapshots without Section 28 explicitly report `NO_COMPLEXITY_DATA`. Older agents, mismatched JAR/native pairs, disconnected sessions, corrupted payloads, or unknown layouts never fabricate empty normal results. After disconnect, the last received window remains readable but is marked `stale`, and configuration or control actions are disallowed.

## Standalone Verification Entrypoints

Verification requires JDK 21+, the Python 3 standard library, a platform-matching native agent, and the agent/server/CLI JARs built from the current reactor. Java agent and protocol bytecode target Java 11; ASM 9.7.1 and other dependencies are managed by the project Maven configuration without introducing external runner services. Supported native binaries are macOS `.dylib`, Linux `.so`, and Windows `.dll`; on Windows, pass explicit `java`/`javac` paths and the built native DLL.

```sh
mvn -o -pl vlx-agent-java,vlx-server,vlx-cli -am package \
  -Dtest=ComplexityPayloadTest,ComplexityRuntimeTest,ScaleRuleTest,ComplexityAnalyzerTest,ComplexityIndexTest,ComplexityApiTest,ComplexityCommandTest \
  -Dsurefire.failIfNoSpecifiedTests=false
java -cp vlx-engine/target/classes tools/complexity/ComplexityNumericCheck.java
python3 tools/complexity/check.py --artifacts target/complexity-check
```

The numeric checker runs 41 deterministic assertions. The real-runtime checker runs 66 fixed assertions (exit code `0` on full pass; non-zero preserves failure logs), covering numeric inputs, arrays, `String` (including non-BMP characters), `Collection`, `Map`, compound expressions, `null`/non-integer/overflow errors, overloads, recursion, exceptions, uncovered methods, independent start/stop, mid-flight config switch/stop, capacity caps, deletion, disconnect, legacy snapshots, backend sorting and window cursors, and field-by-field parity across API, CLI, and saved snapshots. UI fixtures for low sample counts, identical `n`, and all-zero durations are explicitly tagged `synthetic-numeric-only` to test degenerate handling and never serve as real capture evidence. Capacity and extraction-failure snapshots come from a real JVM. Real scaling checks verify observed duration growth at large scale rather than mandating a specific winning model.

Passing `--extended-scales` runs 92 assertions. Additional scenarios invoke real `long` arguments `9007199254740993` and `9007199254740994` 16 times each; the target keeps its work loop bounded while preserving exact input-scale metadata. These checks verify exact samples, width-1 adjacent buckets, backend filtering, precision flags, and degenerate model reasons. Additional real scenarios test single-sample windows, identical-scale windows, and `NaN`/`Infinity`/`null` parameters (which increment extraction failures without creating fabricated samples). Each window and capacity window is stopped and saved before clearing, verifying parity across live export, reopened snapshot, and CLI. `--compiled-source-sha`, `--java-build-source`, and `--native-build-source` record product and build provenance explicitly instead of inferring JAR provenance from the checker's checkout HEAD.

Normal captured durations are non-negative `int64` clock deltas, so non-finite floating-point durations cannot occur. Clock resolution can occasionally yield zero deltas, so real runs are not forced to manufacture all-zero windows; deterministic numeric tests for non-finite statistics and all-zero degeneracy are documented separately from real performance captures.

UI integration verification requires saving the live window from the actual run rather than substituting another capture with matching counts. After completing the target calls and stopping recording, verify that `status` reports stopped before running the capture helper below; do not clear the window or exit the target until saving finishes. `--expected` can include `generation` and `lastSequence` read from live `status`, with all `int64` values encoded as strings:

```bash
python3 tools/complexity/capture_window.py \
  --base http://127.0.0.1:33054 --session <live-session-id> \
  --output <fresh-empty-directory> --cli-jar <matching-cli-jar-path> \
  --source-sha <full-product-source-sha> --java-build-source <actual-java-build-sha> \
  --native-build-source <actual-native-build-sha> --web-source-sha <actual-web-source-sha> \
  --expected '{"retained":"64","dropped":"0"}'
```

The helper requires a live, connected, stopped session and fails if the window changes during capture or if any export disagrees. `capture.json` records the real session ID, `generation`, `windowSequence`, sample generation, config version, capacity/failure counters, absolute snapshot path, and hash; full JSON payloads, CLI command/exit code, and output are saved in the same directory. Use separate fresh directories for numeric windows and capacity windows; for capacity scenarios, pass e.g. `{"retained":"2","dropped":"8","attempted":"10","capacity":"2"}`. Clear or stop the target only after capture completes, preserving all failure evidence. The helper never drives a browser or alters method configurations or recording state.

Test server ports are pinned in `tools/complexity/verification.properties` (`33054`/`33055`). The checker verifies port bindability before launch and fails on conflict rather than dynamically switching ports; adjust ports in that backend configuration file rather than duplicating them in the frontend. `--native`, `--agent-jar`, `--server-jar`, and `--cli-jar` select task-isolated build artifacts, and `--java`/`--javac` select the JDK. `--hold-for-browser 300` keeps a fresh live window open for up to 600 seconds after checks pass for browser UI testing (ensure any outer timeout includes setup time); `--web-workspace <dir>` serves built web assets from that workspace without copying or modifying them. All waits are bounded and processes are terminated by specific `Popen` PID. `--artifacts` must point to a fresh empty directory; JAR and native artifacts are copied before launch to prevent parallel builds from overwriting in-use files, and a `browser-stop` sentinel file can end a held browser fixture early. The artifacts directory stores complete HTTP numeric responses, target/server/CLI logs, snapshots, and source/artifact SHA-256 digests; tokens reside only in permission-restricted temporary files deleted on server exit.

Local verification does not replace final integration re-verification on the target commit, cross-platform CI verification across macOS, Linux, and Windows, or real-browser UI verification.
