# Request Tracing: Across Threads and Across JVMs

Created: 2026-08-31 18:40

Updated: 2026-12-31 15:52

A request rarely runs to completion on a single thread inside a single process. It gets dispatched to thread pools and calls downstream services, leaving a profiler with a set of seemingly unrelated invocations. This document explains how `vlx` links those pieces back together, how much each approach captures, and where misattribution can occur.

## 1. Getting Data in Five Minutes

Cross-process tracing requires passing `trace=true` to `-javaagent`:

```bash
java -agentpath:/path/to/libvlxagent.dylib=cpu=true,output=/tmp/app.vlxsnap \
     -javaagent:/path/to/vlx-agent.jar=trace=true \
     -jar your-app.jar
```

Cross-thread context propagation is controlled by a separate flag:

```bash
     -javaagent:/path/to/vlx-agent.jar=trace=true,asynctrace=callsite
```

With `trace=true` enabled, OkHttp and `java.net.http` requests are replaced at application call sites with a header-enriched copy. **If you do not want tracing to rewrite application bytecode, add `traceinject=off`**; those two clients fall back to the non-rewriting behavior (unable to inject headers, recorded accurately in counters). Trade-offs are detailed in Section 2.

**Both flags are disabled by default.** This is deliberate: tracing reads a header, formats a string, and writes an outbound header at every request boundary, while cross-thread propagation wraps tasks at every submission site. These are per-request and per-submission costs that users who do not need tracing should not pay by default. Measured overhead numbers appear in Section 5.

After capturing a snapshot:

```bash
vprof trace /tmp/app.vlxsnap                     # List traces in this snapshot
vprof trace /tmp/app.vlxsnap --id <trace-id>     # Inspect all spans of one trace in this process
vprof trace /tmp/front.vlxsnap /tmp/back.vlxsnap # Find traces present in both snapshots
```

In the web UI, open **Middleware -> Request Tracing**. When both snapshots are open, expanding a trace provides a direct link to jump to its matching spans in the other snapshot.

## 2. Across JVMs: W3C Trace Context Instead of a Proprietary Format

### Two Terms

A **trace** represents one end-to-end request across all processes it traverses and shares a single trace ID. A **span** represents a segment of work inside one process; a trace is composed of linked spans. When a server receives a request, it starts a span; when it calls a downstream service, it opens a child span whose parent is the server span.

### Header Format

```
traceparent: 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01
             ^^ ^                              ^ ^              ^ ^^
             ver trace-id (16 bytes)              span-id (8 bytes) flags
```

**Why this format.** JProfiler uses a proprietary format recognized only by JProfiler. Adopting W3C Trace Context means that if OpenTelemetry is also collecting on the same request, both tools see the exact same trace ID without manual reconciliation.

None of the subtle rules in the specification are relaxed: hex digits must be lowercase, neither trace ID nor span ID may be all zeros, version `ff` is invalid, and versions newer than `00` still parse the first four fields while ignoring extra trailing fields (forward compatibility mandated by the spec so headers sent by upgraded services do not sever traces).

### Where Headers Are Read and Written

| Boundary | Probe | Action |
|---|---|---|
| Inbound HTTP request | HTTP server probe | Read `traceparent` and continue the upstream trace |
| Outbound HTTP request | HTTP client probe | Write the current span into `traceparent` |
| Send a JMS message | JMS probe | Write into the message's `traceparent` property |
| Receive a JMS message | JMS probe | Read from the received message |
| Send a Kafka message | Kafka probe | Write into the record's headers |
| Poll a batch of Kafka messages | Kafka probe | Read all distinct trace headers in the batch and emit one span per trace |
| Send a gRPC call | gRPC client probe | Write into outbound `Metadata` |
| Receive a gRPC call | gRPC server probe | Read from inbound `Metadata` |

**Both HTTP boundaries reuse existing probe hooks**: those probes already receive the request object on method entry, so no extra instrumentation hook is needed.

**For JMS and Kafka, header read/write points differ from duration measurement points.** These header interception points do not emit extra probe events, keeping original probe timing semantics intact:

| Challenge | How it is handled |
|---|---|
| JMS `send(destination, message)`: description comes from the destination, header must be written to the message | Extract description and header target from different parameters at the same interception point |
| JMS `receive()` and Kafka `poll()`: the message is the **return value** and does not exist on entry | Record a server span on method exit using the measured duration of that call |
| Kafka `send()` can write headers but is asynchronous—timing it measures only enqueueing | Only inject the header on `send()` without emitting an event; duration is still measured at `ProduceRequestResult.await` |

**gRPC maintains detached spans across the full call lifecycle.** When the public `Channel.newCall(MethodDescriptor, CallOptions)` returns, the method descriptor is saved so the full method name is resolved before `start` creates the client span and writes `traceparent` into outbound `Metadata`. The client span remains open until the first close, cancellation, or uncaught exception. On the server side, `startCall` reads the public descriptor and inbound `Metadata`, correlating them with the returned listener. Business callbacks such as `onMessage` and `onClose` temporarily adopt the call's span even across threads and restore the prior thread context in `finally`. Calls and listeners are correlated via a bounded weak-identity table; `DelayedClientCall` and `ClientCallImpl` share the same detached client span through a weak alias, and `DelayedListener` wrappers preserve listener correlation without reading internal private fields or relying solely on `ThreadLocal`.

`onClose(Status, Metadata)` records `OK`, `ERROR`, or `CANCELLED`; an uncaught exception from a synchronous call or business callback prior to first termination records `EXCEPTION/-1`. Sent and received messages are counted separately; legacy `stream.items` continues to count received fragments only and must not be treated as full call counts or bidirectional message totals. Once the first termination takes effect, duplicate notifications do not overwrite the result. Verified compatibility is limited to gRPC 1.68.1: all five call shapes (unary, server streaming, client streaming, bidi streaming, and blocking server streaming) across normal completion, business error, cancellation, failure before the first message, and 24 concurrent calls—producing 44 client calls and 44 server calls (88 native records) per matrix run. An additional callback-exception case with request tracing disabled produces 1 client record (`EXCEPTION/-1`) and 1 server record (`OK`), each with 1 sent and 1 received message. Unknown internal classes or signatures are safely skipped, so compatibility is not claimed for untested versions.

**Class-loading details record actual invocations rather than class-count telemetry.** Records capture start timestamp, wall-clock duration, stable weak loader identity, cache hits, failures, and parent delegation. Verified entry points include `loadClass(String)`, `loadClass(String, boolean)`, and `BuiltinClassLoader.loadClassOrNull(String, boolean)`; bootstrap instrumentation is opened for only two exact classes. Custom class loaders overriding only the public `loadClass(String)` and calling `findClass` directly also have a dedicated entry point, while public, protected, and internal wrapper frames on the same loader for the same class name collapse into a single call. On macOS ARM64 (Apple Silicon, JDK 21), startup attach, dynamic Java agent attach, and first-time explicit enablement each verified 43 records—including 12 isolated loaders and 3 events from the public standalone entry—with identical values across native payloads, live streams, offline snapshots, HTTP API, and CLI. The type index is isolated by weak class-loader identity so ordinary classes sharing a name across loaders are not misclassified as `ClassLoader` subclasses; future cross-loader subclasses of unconfirmed custom parents safely skip their overridden entry while inherited instrumented JDK entries still record calls passing through them. Dynamic attach does not reconstruct pre-attach history; see [Probe Details](probe-details.md) for boundaries around unmodifiable classes and native VM entry points. Cross-platform, container, and CI validation should be confirmed against each target environment.

### What Messaging Middleware Covers and Does Not Cover

The receive-side span **covers only the `receive()` / `poll()` call itself**, not how the application processes messages afterward. Application processing happens in the application's own loop, outside probe visibility. This span answers "did this trace reach this process?" rather than "how long did this process spend handling it?"

**A single Kafka `poll()` returns a batch that may contain multiple traces**: three upstream services may each send one message that the consumer fetches in a single poll. Emitting one span per distinct trace ensures all three connect end-to-end—recording only the first would leave the other two broken in the downstream snapshot.

Deduplication compares the **trace ID** segment rather than the full `traceparent` string: two messages from the same trace emitted by different upstream spans have different parent span IDs and would otherwise be treated as separate traces. Two safety caps apply: at most the first 64 records in a batch are inspected, and at most 8 distinct traces are recorded.

The trade-off is that **the batch duration is shared across all traces in that poll**: `poll()` time belongs to the fetch as a whole and cannot be partitioned per message, so each emitted span carries the same duration. Starting from the second span in a batch, `trace.batchShared` is incremented in snapshot META and surfaced in the UI so users do not naively sum those durations into an inflated total.

**Header injection is one of only two places where the agent modifies target application objects.** Strict rules apply: add only one header, modify nothing else, act only when tracing is explicitly enabled, and return `false` without workarounds if the request object is immutable.

The other place is probe streaming paths: for streams such as Spring AI where no interceptable library method boundary exists, the returned `Flux` is wrapped with reporting callbacks under equally strict rules—element sequence, ordering, errors, and backpressure remain identical, and if wrapping fails, the original stream is returned untouched. See `AiProbe` and `Probe.InterceptPlan.KIND_STREAM_WRAP` for details.

### Which HTTP Clients Support Header Injection

| Client | Injectable? | Reason |
|---|---|---|
| Apache HttpClient 4 | Yes | `HttpMessage.setHeader(String, String)`; request object is mutable |
| Apache HttpClient 5 | Yes | Same, but signature is `(String, Object)`—both must be tried (see below) |
| Spring HTTP clients | Yes | `getHeaders()` returns a mutable header map |
| OkHttp | Yes, via call-site rewriting | `Request` is immutable and exposes no header mutator |
| `java.net.http.HttpClient` | Yes, via call-site rewriting | `HttpRequest` is also immutable and lives in `java.base`, which probes do not instrument |

Failed injection attempts are counted accurately in META under `trace.injectFailed` and displayed prominently in both the CLI and UI. **Making this count visible is essential**: hops where injection failed will not link to downstream snapshots, and hiding that count would mislead users into thinking downstream collection failed.

### Rewriting Immutable Clients at Application Call Sites

Because OkHttp and `java.net.http` request objects are immutable, a probe intercepting method entry cannot inject headers into them. **Never mutate their private fields**—trading application correctness for a trace header is unacceptable.

Instead, the agent rewrites the application's outbound call site to pass a header-enriched copy:

```java
// Original application code
client.send(request, handler);
// After bytecode rewriting
client.send((HttpRequest) TraceInject.withHeader(request), handler);
```

Copies are constructed using each library's own public API (OkHttp's `newBuilder()` and JDK's `HttpRequest.newBuilder(request, filter)`), preserving method, URI, body, timeout, and protocol version while adding the `traceparent` header. Supported call sites are listed in `TraceInjectSites`; call patterns outside that list are not rewritten.

**This approach carries three explicit trade-offs:**

1. **Enabling tracing attaches a bytecode transformer.** Previously, `trace=true` operated strictly inside existing probe hooks without rewriting application bytecode. Passing `traceinject=off` restores the non-rewriting behavior for those two clients.
2. **The outbound call receives a copy rather than the exact object instance constructed by application code.** Because these request objects are immutable value objects, reference equality is rarely used, but code comparing instances by `==` will observe a different reference.
3. **The injected header references the enclosing outer span rather than the client span created later by the HTTP client probe.** This follows from execution order: the request object is finalized at `newCall` / `send`, whereas the client span starts only when the probe intercepts `RealCall.execute()`. As a result, the downstream span's parent is the local enclosing span rather than the outbound HTTP span itself—the trace ID is exact and the parent is a real local span, only **one level coarser**.

Call-site rewriting tracks its own counters separately from `injected` / `injectFailed`: `trace.callsiteInjected` counts successful replacements and `trace.callsiteFailed` counts failures. Merging them would double-count OkHttp calls—once at the rewritten call site and again when the probe observes the request.

**Measured results** (`examples/TraceHttpDemo.java`, 12 frontend rounds plus 1 teardown call, re-run during integration verification):

| Outbound client | `traceinject=off` | `traceinject=on` (default) |
|---|---|---|
| OkHttp: frontend `trace.injectFailed` | 12 | **0** |
| OkHttp: linked hops on backend | 1 | **13** |
| `java.net.http`: frontend `trace.injectFailed` | 0 | 0 |
| `java.net.http`: linked hops on backend | 1 | **13** |

`java.net.http` shows `0` for `injectFailed` in both modes because the probe never intercepts `java.base`, so no in-probe injection attempt fails; effectiveness is measured by the linked downstream hops.

One pitfall worth noting: Apache HttpClient 4 defines `setHeader(String, String)`, whereas 5.x changed it to `setHeader(String, Object)`. Looking up only the `(String, String)` signature silently fails to inject any headers on 5.x without throwing an exception—producing traces that fail to correlate downstream.

### Why RMI Is Not Supported

**RMI's JRMP wire protocol has no concept of request headers.** On the wire, a call consists strictly of: Call byte -> object ID -> operation number -> interface hash -> serialized arguments (`sun/rmi/transport/StreamRemoteCall.java`, lines 75-80). The server deserializes parameters sequentially according to the method signature; inserting even a single extra byte corrupts the stream.

The only hook that appears promising is `UnicastRef.marshalCustomCallData` (`UnicastRef.java:263`). However, its counterpart `UnicastServerRef.unmarshalCustomCallData` (`UnicastServerRef.java:417`) does not read anything from the stream—it only installs a deserialization filter. **The two methods are asymmetric.** If a client writes `traceparent` there, an uninstrumented server leaves those bytes in the stream and tries to deserialize them as the first application argument, breaking every remote call.

Supporting RMI would require deploying the agent on both ends and modifying both methods simultaneously. Because a profiler must never break an application when deployed on only one side, RMI propagation is explicitly excluded (see Section 6).

## 3. Across Threads: Comparing Three Propagation Strategies

### Why the Textbook Approach Does Not Work Here

The textbook solution instruments `ThreadPoolExecutor.execute` / `submit` to wrap tasks at submission time. **That path is blocked in this codebase**: `BootstrapWhitelist.NEVER` explicitly forbids `java/util/concurrent/`, and for good reason—the agent's own rate limiter relies on `AtomicLong`. Instrumenting `java/util/concurrent/` creates a feedback loop where the rate limiter invokes instrumentation, which invokes the rate limiter, turning the JVM into a silent 100%-CPU hang. That exclusion list is enforced at class-load time and fails the build if violated.

Three alternative approaches were therefore benchmarked for missed and misattributed propagation before choosing one.

### Measured Accuracy

The benchmark target is `examples/AsyncTraceDemo.java`: 8 requests, each dispatching 10 tasks via 10 distinct submission patterns (80 tasks total). Each task's description embeds its **expected** owning request, allowing the verifier to classify every task precisely into linked, missed, or misattributed.

| Mode | Linked | Missed | Misattributed | Miss rate | Misattribution rate |
|---|---|---|---|---|---|
| `off` (default) | 0 | 80 | 0 | 100% | 0% |
| `callsite` | 72 | 8 | 0 | 10% | **0%** |
| `task` | 16 | 64 | 0 | 80% | 0% |
| `inherit` | 22 | 16 | 42 | 20% | **52.5%** |

`callsite` originally linked 64 and missed 16 (20% miss rate): blocking-queue handoffs and `java.util.Timer`. `java.util.Timer` is now supported (see below), leaving only the 8 blocking-queue handoffs.

**The third column is what matters most.** Missed calls appear in the UI as "unassigned to any endpoint"—immediately visible as missing data. Misattributed calls assign one request's work to a different request, producing plausible-looking but silently wrong numbers that cannot be spotted without ground truth.

### Zero Misattribution Under Concurrency

The benchmark above executes requests **sequentially** so that misattribution has an unambiguous ground truth, but it cannot prove thread safety under real concurrency.

`examples/ConcurrentTraceDemo.java` covers concurrency: **24 requests are issued concurrently by 8 driver threads, competing for the same 4-thread pool**. Worker threads continuously switch between tasks from different requests; any failure to restore context on task exit immediately surfaces as misattribution.

| Mode | Linked | Missed | Misattributed |
|---|---|---|---|
| `off` | 0 | 144 | 0 |
| `callsite` | **144** | 0 | **0** |

All 6 submission patterns in this target are supported (no blind spots), so `callsite` must link 100% of tasks. **Zero misattribution** is the core invariant verified here.

### GUI Event Queues and Coroutines

GUI and coroutine propagation are verified with dedicated targets (`examples/AwtEventQueueDemo.java` and `examples/CoroutineTraceDemo.kt`) and checker (`tools/AwtCoroutineCheck.java`).

The AWT target runs 8 requests, each dispatching 4 tasks to the Event Dispatch Thread (`EventQueue` and `SwingUtilities`, both `invokeLater` and `invokeAndWait`), totaling 32 tasks. It runs headless—the EDT operates normally in headless mode without needing a window.

| Mode | Linked | Missed | Misattributed |
|---|---|---|---|
| `off` | 0 | 32 | 0 |
| `callsite` | **32** | 0 | **0** |

The coroutine target runs 6 requests across 4 work stages each (24 total): dispatching to the common pool, switching to a processing thread, **resuming after a 60 ms suspension**, and dispatching again after returning to the request thread.

| Mode | Linked | Missed | Misattributed |
|---|---|---|---|
| `off` | 0 | 24 | 0 |
| `callsite` | **24** | **0** | **0** |

The legacy baseline was 18/24, missing all 6 post-suspension resumptions. Context is now bound to the real continuation: captured at construction, restored before `invokeSuspend`, retained when returning the suspension marker, and released on normal or exceptional completion. The worker thread's prior context is fully restored after each segment, preventing `DefaultExecutor` or pool workers from sticking to whichever request used them first. Associations use bounded weak-identity keys whose values hold numeric context, wait state, and weak lifecycle indices without retaining strong references to application `Job` instances.

`examples/CoroutineLifecycleDemo.kt` further verifies 8 concurrent requests with 17 work units each, covering nested coroutines, dispatcher switches, multiple `delay` calls, named `suspend` functions, cancellation, timeout, exceptions, and normal completion. The deterministic expectation is 136/136 correctly linked with zero missed and zero misattributed units, plus verified thread-context restoration and lifecycle entry cleanup (checked by `tools/CoroutineLifecycleCheck.java`). `CoroutineUnstartedCancellationDemo.kt` retains business references to 16 cancelled `Job` objects across lazy `launch`/`async` and pre-cancelled parent jobs, verifying that all continuation/job associations are released without relying on GC. Standard `JobSupport` completion hooks cover terminations that never enter `invokeSuspend`, and `CoroutineUnstartedCancellationCheck.java` verifies 16 root spans, zero child calls, and unmeasured wait. Additionally, `CoroutineParallelWaitDemo.kt` / `CoroutineParallelWaitCheck.java` exercises 4 concurrent requests, 8 parallel child coroutines, and 16 work units to confirm that overlapping waits are measured by interval union while preserving two segments of uninstrumented wall-clock blocking per request—preventing naive summation clamped to total duration from masking duplicate accumulation.

SWT is verified with `examples/SwtTraceDemo.java` and `tools/SwtTraceCheck.java`: 8 requests calling both `Display.asyncExec` and `syncExec`, expecting 16/16 linked tasks and exact parent links across 8 server spans and 16 child spans. On macOS Cocoa aarch64 with SWT 3.134.0, execution requires `-XstartOnFirstThread` inside a login session connected to the window server running a real `Display` event loop; headless bytecode rewriting alone cannot be counted as passing this check.

### How the Three Strategies Work

**`callsite` (selected)** rewrites **submission sites** inside application classes. Because `executor.submit(task)` resides in an application class outside the bootstrap exclusion zone, the transformer can wrap the task argument with the submission-time context and restore it during execution.

Its blind spot is that the list of recognized submission methods is maintained manually (see `SubmissionSites`); methods outside the list are not rewritten. The remaining 10% miss rate in the benchmark comes from a single pattern: **blocking-queue handoffs**, where one thread puts a task into a queue and a long-lived consumer thread polls it—there is no submission method to rewrite. That is an inherent property of call-site rewriting rather than an oversight.

**`java.util.Timer` uses a second pattern under `callsite`: record without replacing.** `Timer` has submission methods (`schedule` / `scheduleAtFixedRate`), but they accept `TimerTask`, an abstract class rather than an interface. Wrapping it would require creating a new `TimerTask` subclass that `Timer` schedules instead, which would break application calls to `cancel()` on the original task instance. Therefore, the submission site **attaches context to the task object without replacing it**, and context restoration is instrumented into the `TimerTask` subclass's `run()` method (`AsyncTaskTransformer.forTimerTasks()`). This captures context at **submission time**, which is more accurate than the `task` mode's construction-time capture.

**`task` (rejected)** instruments application `Runnable` / `Callable` implementations to capture context in the constructor and restore it in `run()`. It misses all lambdas: classes generated at runtime via `LambdaMetafactory` for `executor.submit(() -> doWork())` are invisible to standard class-file transformers, and modern Java code predominantly uses lambdas. It also risks subtle misattribution by capturing context at **construction time** rather than **submission time** when tasks are built ahead of time and submitted later.

**`inherit` (rejected)** inherits context from the parent thread via `InheritableThreadLocal` without bytecode instrumentation. This is **fundamentally broken for thread pools**: pooled worker threads are created lazily on first use, so the first request's context stays permanently glued to those workers and every subsequent request running on them gets misattributed to the first request—accounting for the 42 misattributions out of 80 tasks. It remains in the codebase solely so the misattribution benchmark stays reproducible in the regression suite.

### Recognized Submission Sites

The `SubmissionSites` table restricts target receivers to `java.util.concurrent`, `java.lang.Thread`, Spring `TaskExecutor`, Jakarta EE `ManagedExecutorService`, GUI event queues, and Kotlin coroutine dispatchers:

- `Executor.execute(Runnable)`
- All three overloads of `ExecutorService.submit`
- `ScheduledExecutorService.schedule`, `scheduleAtFixedRate`, and `scheduleWithFixedDelay`
- `CompletableFuture.runAsync` and `supplyAsync`
- All four overloads of `new Thread(Runnable)` plus virtual threads (`Thread.ofVirtual().start(...)`)
- GUI event queues: `EventQueue.invokeLater` / `invokeAndWait`, `SwingUtilities.invokeLater` / `invokeAndWait`, and SWT `Display.asyncExec` / `syncExec`. Although `SwingUtilities` delegates to `EventQueue`, that delegation lives inside JDK classes that are not rewritten, so both pairs must be listed explicitly.
- Kotlin coroutines: `CoroutineDispatcher.dispatch(context, block)` and `dispatchYield`.
- **Generic fallback**: any method in `java.util.concurrent` whose final parameter is `Executor` wraps that executor. This single rule covers the entire family of `CompletableFuture` async methods (`thenApplyAsync(fn, executor)`, `thenRunAsync`, `whenCompleteAsync`, etc.) without having to enumerate every functional interface signature.

**Two internal categories are explicitly excluded to prevent hard-won misattribution bugs.** Both stem from the same root cause: pool worker threads and framework timer threads are created **lazily on first use**. If the thread's lifecycle is wrapped in whichever request happened to trigger creation, every subsequent context-less task on that thread is misattributed to that initial request:

- Internal thread-pool `Runnable` classes under `java.util.concurrent` (such as `ThreadPoolExecutor$Worker`) are never wrapped.
- Inside `kotlinx.coroutines`, only `dispatch` is rewritten; all other internal submission sites in the library are left untouched. In particular, `kotlinx.coroutines.DefaultExecutor` is lazily started on the first `delay` call—wrapping it caused 10 misattributions out of 24 tasks in early testing.

The lifetime of pool workers and framework timers has nothing to do with which request initialized them; only the submitted user tasks themselves should carry request context.

**Why matching uses method name and descriptor rather than receiver type.** Bytecode invoke instructions encode the variable's static type at the call site. The same pool declared as `Executor`, `ExecutorService`, or `ThreadPoolExecutor` emits three different owner types; matching by owner type would risk silent misses whenever a subtype or interface was omitted.

### How Span Wait Time Is Populated

`durationNanos` records the span's wall-clock duration. When a coroutine suspends, the start timestamp is captured from the real suspension notification and backfilled into the span's shared wait state upon the next resumption of the same continuation (even on a different thread). Overlapping wait intervals within the same span are merged by set union with support for out-of-order backfill, preventing parallel child waits from being naively summed as end-to-end latency. Once a span closes, it stops accepting wait updates and never re-settles a closed span.

`waitNanos` records the wall-clock time covered by observed suspension intervals. `durationNanos - waitNanos` is the wall-clock time not covered by those intervals—encompassing execution, other blocking operations, and scheduling—and is **not actual CPU time**. Generic task queue-to-start latency is not written into coroutine wait time. Explicit known waits can still be recorded via `TraceContext.noteWait`; callers should avoid summing overlapping intervals as independent durations.

Each span tracks at most 1,024 disjoint wait intervals. When capacity is exceeded, known intervals are retained and the measurement is marked incomplete. Snapshots and live streams reuse high flag bits in the existing layout: `WAIT_MEASURED=0x100` indicates measured wait data is present, and `WAIT_INCOMPLETE=0x200` indicates incomplete measurement. Outbound W3C `traceparent` headers propagate only the low 8 bits. Unmeasured, complete, and incomplete states must be displayed distinctly; unmeasured must never be interpreted as zero wait. Older snapshots without these high bits retain "unmeasured" semantics, and negative values are never used to encode absence.

### Two Bytecode Rewriting Rules That Must Not Be Violated

Both rules come from real startup crashes—not missing data, but complete JVM failure to boot the target application:

1. **Never load the class currently being instrumented while computing stack map frames.** `transform` runs while the JVM is still defining that class; calling `Class.forName` on it triggers a duplicate definition:

```
LinkageError: loader 'app' attempted duplicate abstract class definition
  for org.apache.catalina.core.ContainerBase
```

`SafeClassWriter` detects the class currently under transformation and returns `java/lang/Object` directly.

2. **`LocalVariablesSorter` must only be used with `COMPUTE_FRAMES`.** Because it renumbers local variables and rewrites stack map frames, pairing it with `COMPUTE_MAXS` fails verification:

```
VerifyError: Stack map does not match the one at exception handler 124
```

Call-site rewriting avoids both pitfalls by allocating new local slots strictly past the method's original `maxLocals` (counted in a first pass), leaving all original slot indices and stack map frames untouched. Omitting extra slots from stack map frames is valid because frames are permitted to be shorter than `max_locals`, eliminating any need to recompute frames or query common superclasses.

An integration test running Tomcat + H2 with cross-thread propagation and tracing enabled guards both invariants. **Micro-benchmarks alone cannot catch these bugs**—all four modes passed `AsyncTraceDemo` cleanly while failing to boot a real framework.

## 3.5 Wall-Clock Duration, Measured Wait, and Measurement Completeness

Every span stores `durationNanos` and `waitNanos`. The backend also returns `waitMeasured`, `waitComplete`, and `cpuTimeMeasured=false`. `uncoveredWallNanos` is emitted only when wait measurement is complete; it represents wall-clock time not covered by measured wait, not CPU time. The legacy `busyNanos` field and CLI `--sort busy` option are preserved for backwards compatibility and must not be labeled as actual CPU time. Live sessions and offline snapshots interpret the same flag bits.

The CLI distinguishes unmeasured, incomplete, and complete wait per span while retaining `--sort wait` and `--sort busy`. Aggregate wait sums across spans are useful for inspecting total recorded suspension time, not end-to-end request latency: nested spans may overlap in time, and while intervals within a single span are unioned, cross-span totals cannot deduplicate overlap across spans.

Explicit collection APIs are `TraceContext.noteWait(nanos)` and `noteWaitSince(startNanos)`. Real continuation suspensions backfill their owning span through a shared handle; cross-thread adopted contexts share the same handle so popping a worker thread's temporary adopted frame never drops recorded wait. Finalized wait is clamped to `[0, durationNanos]` to avoid contradictory durations.

Wait updates publish the numeric value and measurement flags atomically as an immutable state object. When normal or detached spans close, they freeze the published state without blocking on update locks and reject any subsequent updates. If span close overlaps an in-progress update, spans with already-measured intervals are marked incomplete while spans with none remain unmeasured. Interval updates always compute set unions, and the capacity-exhausted incomplete flag is never cleared by subsequent updates.

Current entry points ignore non-positive waits and intervals, and spans with no observed suspensions are not marked measured. Accordingly, normal sequential paths have no deterministic "complete with exact zero wait" case. While the protocol and UI still distinguish complete-zero from unmeasured, static checks on zero rendering cannot substitute for real runtime evidence, nor may an inconsistent zero from a close race be interpreted as "confirmed zero wait."

### Matching Agent JAR and Native Library Builds

A mismatch between `libvlxagent` and `vlx-agent.jar` previously caused silent data corruption: an older Java signature declaring 8 parameters linked by short JNI name to a newer C++ implementation reading 9 parameters, reading stack garbage as `waitNanos`. Every span appeared to have `waitNanos == durationNanos` ("100% waiting, 0% working") with no error reported.

Two safeguards now prevent this in both directions. The native library exports the long JNI symbol name including the full parameter descriptor, causing an immediate link failure if signatures diverge. In addition, Java verifies a span layout version against native at startup; on mismatch, span recording is disabled entirely and a clear build-mismatch error is logged. Recording nothing is strictly preferable to recording plausible-looking garbage.

## 4. The "Untraced Calls" Hint in the UI

The Request Tracing page displays a notice when `N calls do not belong to any request`. This number is derived from existing probe events that carry no split context—in a snapshot that otherwise has request splits, these events almost always indicate calls executed on another thread where context was not propagated.

That hint directly pairs with cross-thread propagation: seeing a non-zero count is the signal to re-capture with `asynctrace=callsite`.

## 5. Overhead

`examples/AsyncTraceCostBench.java` measures the incremental nanosecond cost per task submission using an in-place `Executor` (`Runnable::run`) rather than a real thread pool—a real pool queues hundreds of thousands of tasks because the submitter outruns workers by an order of magnitude, turning the benchmark into queue resizing and GC noise with 3x run-to-run variance.

Measured on macOS ARM64 (Apple Silicon, JDK 21), best of 5 rounds, 2,000,000 submissions per round:

| Configuration | Per submission |
|---|---|
| No agent | 1.715 ns |
| Agent attached, `asynctrace=off` (default) | 1.735 ns |
| Agent attached, `asynctrace=callsite` | 3.147 ns |

These three measurements are re-run in the benchmark suite, which asserts ratios rather than absolute timings to absorb host load jitter.

**There is zero measurable overhead when disabled**, because the transformer is never registered—not a single bytecode instruction changes, and the JIT compiles the untouched application code.

When enabled, each submission costs roughly 1.4 ns extra when outside an active request (inside an active request, one wrapper object allocation is also incurred). Against millisecond-scale tasks this is negligible; for workloads submitting hundreds of thousands of micro-tasks per second, leave it disabled.

Cross-process tracing overhead is not benchmarked separately: it runs only at request boundaries (one header read, string format, and header write), where a few hundred nanoseconds are negligible relative to millisecond-scale network calls.

## 6. Known Limitations and Out-of-Scope Items

- **Long-lived application threads created inside a request are attributed to that request.** Thread-pool workers and framework timer threads are filtered out (see Section 3), but application code calling `new Thread(daemonLoop).start()` inside a request looks identical at the call site to spawning a helper thread for that request.
- **Coroutine coverage is scoped to standard Kotlin JVM state machines.** Coverage applies to `BaseContinuationImpl`, compiler-generated `invokeSuspend`, and standard suspension notifications; custom hand-written continuations, non-standard compilers, or untransformed classes are outside verified coverage. Continuations already suspended before dynamic attach without captured context cannot recover prior parent links or earlier wait time.
- **Measured wait does not capture all forms of blocking.** Uninstrumented I/O, platform thread blocking, and scheduler delays are not reported as measured coroutine wait. Interval table overflow marks a span incomplete, and tasks continuing after their owning span closes cannot backfill wait.
- **SWT requires a real graphical environment.** macOS requires `-XstartOnFirstThread` and an active window server; headless CI runners cannot substitute for a real event-loop run.
- **RMI is not supported.** As explained in Section 2, JRMP has no header mechanism, and single-sided non-breaking deployment is a hard requirement of the agent.
- **gRPC lifecycle compatibility is limited to verified versions and shapes.** Full method names, terminal states, and independent bidirectional message counts are supported as described in Section 2; unknown internal classes or signatures are skipped safely, and missing data must not be interpreted as normal completion or zero messages. The verified version is gRPC 1.68.1; see [Probe Details](probe-details.md) for full scope.
- **Messaging receive-side tracing does not cover post-receive application processing.** Handling happens inside application callbacks such as `MessageListener.onMessage`, which fall outside package-prefix-scoped middleware probes.
- **Call-site header injection covers only patterns in `TraceInjectSites`.** Like `asynctrace=callsite`, patterns outside that maintained list are not rewritten.
