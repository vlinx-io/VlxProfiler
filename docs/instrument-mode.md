# Instrumentation Mode

Created: 2026-08-31 16:45

Updated: 2026-12-31 15:52

In short: **instrumentation counts exact method invocation counts, whereas sampling cannot.** The trade-off is roughly 20 nanoseconds of overhead per instrumented call, so you must narrow the scope to your own code with a method filter first.

## Instrumentation vs. Sampling

Sampling interrupts threads periodically to see where they are executing and infers where time goes from sample distribution. Because overhead depends only on sampling frequency—not on call rate—it is safe to run in production. The trade-off is that invocation counts can only be estimated, and very short methods rarely show up: a 200 ns method sampled every 10 ms may not be hit even once across a million calls.

Instrumentation injects entry and exit hooks into each matched method. Invocation counts are exact and even short methods are captured, at the cost of a few dozen nanoseconds per call (around 20 ns in local benchmarks).

Rule of thumb: **use sampling to find where time goes; use instrumentation to find out how many times a method is actually called.**

## How to Enable

Both core options live on the native agent (`-agentpath`) rather than `-javaagent`. Keeping them together prevents a common mistake where one flag is toggled without the other, producing an empty instrumentation view that looks identical to a misconfigured filter.

```
-agentpath:libvlxagent.dylib=mode=instrument,instrfilter=profiled:com.example,output=a.vlxsnap
-javaagent:vlx-agent.jar
```

`-javaagent` must still be attached because bytecode transformation runs in the Java agent. Attaching only `-agentpath` enables instrumentation mode without instrumenting any methods.

Passing `instrfilter=` without `mode=instrument` causes the agent to refuse startup with an explicit error instead of silently doing nothing.

### Options

| Option | Description |
| --- | --- |
| `mode=instrument` | Enables instrumentation capture (default is `mode=sample`). |
| `instrfilter=<rules>` | Specifies which classes to instrument (see syntax below). |
| `maxinstrclasses=<count>` | Maximum number of instrumented classes (default `20000`); passed on `-javaagent`. |

## Method Filters: A Prerequisite, Not an Optimization

Instrumenting an entire Spring application without a filter injects hooks into tens of thousands of methods and makes execution unusable. In local benchmarks on the same target, wide instrumentation added 182 ns per iteration, whereas narrowing the filter to application code dropped it to 21 ns—**an 89% overhead reduction from a single filter rule**.

The syntax matches the UI's Method Filters: `kind:pattern`, separated by semicolons:

```
instrfilter=profiled:com.example;ignored:com.example.generated
```

Three kinds are supported and can be abbreviated to `p`, `c`, or `i`:

- `profiled` (expanded) -> **instrumented**, with every level creating its own Call Tree node.
- `compact` (folded) -> **instrumented**, but only the **first** method entered from profiled code creates a node; deeper calls inside the compact region roll up into that single node.
- `ignored` -> **not instrumented**.

### What `compact` Folds

Time spent inside folded calls is never lost—it is simply aggregated into the boundary node rather than shown as separate rows. For example, when application code calls `DispatcherServlet.doDispatch` and Spring descends thirty frames internally, the Call Tree shows one `doDispatch` node with the full duration of the call. That is what distinguishes `compact` from `ignored`.

If folded framework code **calls back** into `profiled` application code (such as a framework invoking your controller), that callback expands again as normal. Calling back out into a `compact` region from that callback starts a fresh boundary node.

Detecting whether a call is the first entry into a compact region uses the runtime shadow stack: on entering a `compact` method, the hook checks whether the top frame is already `compact`. If so, it is inside the region and skips creating a node; otherwise (or if the stack is empty) it records a boundary node. That check is a single array read and comparison—no method table lookup on the hot path.

Two snapshot `META` keys track this behavior: `instrument.compactClasses` records how many classes were instrumented as `compact`, and `instrument.compactFoldedCalls` records how many calls were rolled into their caller. Do not confuse `compactFoldedCalls` with `instrument.truncatedCalls`—truncation means dropped data, whereas folding means time was rolled up into the enclosing node.

### Evaluation Order and First-Rule Default

Rules are evaluated top to bottom, and the first match wins. When no rule matches, the default is the inverse of the **first rule's** kind:

- First rule is `profiled` (an allowlist) -> unmatched classes default to `compact`.
- First rule is `compact` or `ignored` (a denylist) -> unmatched classes default to `profiled` (instrumented).

### Explicit `compact` Is Instrumented; Defaulted `compact` Is Not

This is the one place where capture-time filtering differs from UI filtering, purely for scale:

- Explicitly specified `compact:org.springframework` -> **instrumented**, because the package scope is bounded.
- Defaulted `compact` resulting from an allowlist (`profiled:com.example`) -> **not instrumented**, because it covers every other class on the classpath and instrumenting all of them would defeat the purpose of an allowlist.

To see the boundary into a specific framework, list it explicitly:

```
instrfilter=profiled:com.example;compact:org.springframework
```

Classification itself matches the UI identically (`com.thirdparty` and `com.whoever` both classify as `compact`); the divergence applies only to whether bytecode instrumentation is injected.

As a result, the two most common configurations take a single rule: allowlist `profiled:com.example`, or denylist `compact:com.noisy`.

### Built-In Safety Denylist

A hardcoded safety list (`InstrumentFilter.ALWAYS_IGNORED`) covers the JDK, common frameworks, and the profiler itself. When no user rule matches, anything on this list is never instrumented.

Without it, a denylist configuration would flip the default to `profiled` and instrument methods like `java.lang.String.length`, which can run tens of millions of times per second and stall the JVM.

Explicit user rules take precedence: writing `profiled:org.springframework.web` instruments it as requested. The safety list applies only when no user rule matches.

## Auto-Tuning: Narrowing the Filter

First-time instrumentation runs almost always start too wide—you know which package to inspect, but not which trivial helper inside it is called millions of times per second. The target slows to a crawl, and most of that method's recorded time is instrumentation overhead itself.

```
vprof instrument a.vlxsnap --tune
```

Example output:

```
Measured overhead: 18.4 ns per call. Total recorded invocations: 2,003,803.
Instrumentation overhead: 36.8 ms (23% of self time + instrumentation overhead).

The following classes are not cost-effective to instrument (overhead exceeds one-third of their total time):

           Invocations       Self Time        Overhead   Share  Class (top method by count)
             2,000,001         19.2 ms         36.8 ms     66%  InstrumentDemo$Trivial (value)

Add this rule to your agent options:
  instrfilter=ignored:InstrumentDemo$Trivial
```

Tuning compares instrumentation cost against the method's own self time. Per-call overhead is benchmarked by the agent at startup (subtracting a control loop from an instrumented loop and taking the minimum) and stored in the snapshot's `instrument.nanosPerCall` metadata.

**Why re-measure on every startup instead of hardcoding a constant:** per-call cost varies by up to 3x depending on CPU architecture, JIT inlining, and host load. A hardcoded estimate would give bad advice on half of all machines—and ignoring a real hot spot based on bad advice is worse than giving no advice at all.

If a snapshot lacks `instrument.nanosPerCall`, `--tune` reports that it cannot make a recommendation rather than guessing.

## Viewing the Data

Both the Web UI and CLI share the Call Tree presentation with sampling, adding an **Invocations** column and labeling the data source as instrumentation rather than sampling.

```
vprof instrument a.vlxsnap            # Methods sorted by invocation count
vprof instrument a.vlxsnap --tune     # Suggestions for narrowing instrfilter
```

Server endpoints:

| Endpoint | Description |
| --- | --- |
| `GET /api/sessions/{id}/instrument/tree` | Call Tree (same query parameters as `cpu/tree`) |
| `GET /api/sessions/{id}/instrument/hotspots` | Hot Spots table |
| `GET /api/sessions/{id}/instrument/flame` | Flame Graph |
| `GET /api/sessions/{id}/instrument/tuning` | Auto-tuning recommendations |

These live under dedicated paths rather than a query flag on `/cpu/...` because exact counts and statistical samples have different semantics and should remain distinct at the API boundary.

**Never add instrumentation timings and sampling timings together.** Mixing exact measurements with statistical estimates produces meaningless totals.

## Implementation Details

### Recording a Per-Thread Tree Instead of Individual Events

Probes intercept a handful of methods and emit events with 32-frame stacks. Instrumentation can intercept tens of thousands of methods invoked tens of millions of times per second—emitting an event per call would exhaust memory in seconds.

Instead, each thread maintains its own call tree: entering a method advances to (or creates) the child node along the current path, and exiting adds the invocation's duration to that node. A million calls along the same path occupy a single node storing `1,000,000 calls, 12.3 s total`.

Because trees are thread-local, the hot path needs zero synchronization. Per-thread trees are merged only on the cold path when writing a snapshot.

### Independent Pipeline from Probes

Instrumentation shares only the ASM layer and snapshot container format with probes—not the event model, rate limiter, or stack capture:

- Probes enforce per-second rate limits because call frequency on intercepted middleware methods is unpredictable; instrumentation trees naturally converge on finite call paths and do not use rate limiting, which would discard valid counts.
- Probes capture 32-frame stacks per event; instrumentation captures no stack traces because the tree position itself encodes the call path.

Keeping the pipelines separate guarantees users always know whether numbers are exact counts, statistical samples, or rate-limited probe events.

### Injected Bytecode Shape

```java
Object token = InstrumentRuntime.onEnter(methodId);
try {
    ... original method body ...
    InstrumentRuntime.onExit(token);      // before every return
} catch (Throwable t) {
    InstrumentRuntime.onExit(token);
    throw t;
}
```

The catch-all handler is essential: without it, a method that exits via exception would push onto the shadow stack without popping, eventually causing the thread to drop all instrumentation once the depth limit is reached.

The catch-all handler must be registered **last**. JVM exception tables match entries in registration order; placing it earlier would intercept exceptions before the method's own `catch` blocks and alter application behavior even if rethrown.

### Constructors and Class Initializers

The bytecode verifier forbids an exception handler from covering instructions before `this` is initialized (prior to `super()`). ASM's `AdviceAdapter` handles this automatically because `onMethodEnter` fires immediately after `super()`.

Class initializers (`<clinit>`) are not instrumented. Each runs only once per class and executes mid-class-loading, when the instrumentation runtime itself may not yet be initialized and could recurse infinitely.

### Three Hot-Path Disciplines

On the hot path: no exceptions, no allocations, and no locks.

- **No exceptions**: boundary checks replace every `throw`. An exception thrown by instrumentation would unwind through application frames and look like an inexplicable application bug.
- **No allocations**: steady-state recording allocates zero objects. Backing arrays are pre-allocated and grow geometrically, stabilizing after a few thousand calls (except for the one-time thread-state initialization when a thread is first seen).
- **No locks**: state is strictly thread-local with no synchronization on the hot path.

## Caps and Accounting

When any limit is hit, instrumentation drops excess entries and records the exact accounting rather than stopping capture or dropping silently:

| Limit | Default | Behavior When Reached |
| --- | --- | --- |
| Instrumented classes | 20,000 | Stops instrumenting new classes, logs once, increments `instrument.skippedByCap` |
| Tree nodes per thread | 131,072 | Stops allocating new nodes, increments `instrument.truncatedCalls` |
| Shadow stack depth | 1,024 | Deeper calls are skipped while keeping push/pop balanced, increments `instrument.truncatedCalls` |
| Threads with dedicated trees | 4,096 | Additional threads are not recorded, increments `instrument.threadOverflow` |

Snapshot `META` also records `instrument.filter` (active filter), `instrument.nanosPerCall` (measured per-call overhead), `instrument.classes` and `instrument.methods` (actual instrumented counts), and `instrument.transformFailures` (classes skipped due to bytecode transformation errors).

Without explicit accounting, truncated instrumentation data would be indistinguishable from complete data.
