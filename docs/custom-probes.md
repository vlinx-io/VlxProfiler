# Custom Probes

Created: 2026-08-30 23:05

Updated: 2026-12-27 17:15

Fifteen built-in probes ship with vlx-profiler: ten are enabled by default (JDBC, HTTP Server, HTTP Client, JPA/Hibernate, Redis, MongoDB, Kafka, gRPC Server, gRPC Client, JMS), and five (`files`, `sockets`, `processes`, `jndi`, `rmi`) instrument JDK classes and must be opted into explicitly via `probes=`—see the "Middleware Probes" section in `README.md`. Together they cover the most common bottlenecks. Beyond those lies the long tail: Dubbo, RocketMQ, or splitting application methods by tenant or batch job type.

Custom probes let you fill those gaps by writing a YAML definition or adding an annotation to your code, without modifying the agent. Once attached, custom probes appear alongside built-in probes in the UI with the same probe list, payload grouping, drill-down views, and rate limiting.

## Five-Minute Quick Start

Suppose you want to observe an in-house RPC framework whose client looks like this:

```java
package com.acme.rpc;

public final class AcmeInvoker {
    public String invoke(RpcInvocation invocation) throws IOException { ... }
}
```

`RpcInvocation` exposes `getMethodName()`, returning which RPC method is being called.

**Step 1: Write a definition file** (`probes.yaml`):

```yaml
probes:
  - name: acmerpc
    displayName: Acme RPC
    classes: "com.acme.rpc.**"
    methods:
      - method: invoke
        payload: arg0.getMethodName()
```

**Step 2: Attach the agent**:

```bash
java -agentpath:/path/to/libvlxagent.dylib=cpu=true,output=/tmp/app.vlxsnap \
     -javaagent:/path/to/vlx-agent.jar=probefile=/path/to/probes.yaml \
     -jar your-app.jar
```

On startup, the agent logs:

```
[INFO] [vlx] Custom probe acmerpc (Acme RPC) attached: intercepting 1 rule on com.acme.rpc.**
```

**Step 3: Inspect the data**. When the process exits, open the snapshot in `vlx-server`. On the **Probes** page you will see an **Acme RPC** entry tagged as **Custom**, with duration rankings grouped by RPC method name and call stacks for individual invocations.

A complete working example lives in `examples/acme/`—a small TCP RPC framework with real encoding/decoding and round-trips, paired with `examples/acme/probes.yaml`.

Note that `probes=` controls built-in probes only. Any probe listed in your custom definition is enabled automatically; requiring you to repeat its name in `probes=` would only add another place for configuration drift.

## Definition File Reference

```yaml
probes:
  - name: acmerpc              # Unique probe identifier used in snapshots and the UI
    displayName: Acme RPC      # UI display label (defaults to name)
    classes: "com.acme.rpc.**" # Class pattern (three supported forms; see below)
    normalize: raw             # Payload normalization mode (see below)
    methods:
      - method: invoke                 # Exact method name
        kind: payload                  # payload (default) or split
        payload: arg0.getMethodName()  # Payload extractor (omit to record timing only)
```

Two `kind` modes are supported:

- `payload`: records a description at the call site to answer "what did this call do and how long did it take?"
- `split`: splits the Call Tree to answer "which request, job, or tenant owns this cost?" Every event recorded while the split method executes is attributed under it, showing everything invoked on behalf of that unit of work.

`normalize` controls how payload strings are collapsed into templates: `raw` (default, verbatim), `sql`, `url`, or `redis`. Without normalization, payloads containing literals—such as `where id=1` and `where id=2`—each form their own group and overwhelm aggregation. Set `normalize` when your payload is SQL, a URL, or a Redis command.

## Class Name Patterns

| Pattern | Meaning |
| --- | --- |
| `com.acme.rpc.AcmeInvoker` | Exact single class |
| `com.acme.rpc.**` | Package and all subpackages |
| `com.acme.job.*Job` | Direct package members (no subpackages) whose simple name ends with `Job` |

**Only these three forms are supported—no general wildcards.** Patterns like `com.*.rpc.**` are rejected at load time with guidance on how to rewrite them.

This constraint exists because the agent evaluates every loaded class against active probe patterns—tens of thousands of times during application startup. These three forms compile to simple string prefix/suffix checks, whereas general wildcards would require regex or backtracking on every class load and add startup latency directly to your application.

## Payload Extraction

`payload` specifies a getter chain in one of four forms:

| Expression | Meaning |
| --- | --- |
| `arg0` | Parameter 0 itself (must be a `String`) |
| `arg0.getName()` | One zero-arg method call on parameter 0 |
| `this.getJobName()` | One zero-arg method call on the receiver |
| `arg0.getPeer().getAddress()` | Up to three chained calls |

The rules are intentionally strict:

- **Zero-arg methods only**: no arguments and no direct field access.
- **The final step must return `String` or a primitive**, and intermediate steps must return objects. Accepting arbitrary return types would require calling `toString()`, executing arbitrary user code on the application's hot path.
- **At most three steps**: longer chains run more application code on every intercepted invocation.

Syntax errors are reported **when loading the definition**, pointing to the exact file line. Parameter index mismatches against a method signature are reported **at class load time**, naming the mismatched method. The only error deferred to runtime is a missing method on a concrete subclass, which logs an error identifying the chain step and class and increments the UI's payload extraction failure counter.

### Extractor Methods Must Be Read-Only

This rule matters more than all of the syntax rules above.

Payload extractors execute on the **application thread's hot path**. Calling a method that mutates state, performs network I/O, or acquires locks can turn the profiler itself into the cause of a production outage. The profiler cannot determine whether an arbitrary method is side-effect-free—you know whether `getMethodName()` is pure, so that judgment rests with you.

What the profiler can do is measure the cost: the UI displays custom probe payload extraction overhead, showing average extraction time per call and its share of the probe's total duration. If those numbers look high, simplify the extractor.

## One-Line Command-Line Form

For quick ad-hoc checks without creating a file:

```bash
-javaagent:vlx-agent.jar=probe=acmerpc:com.acme.rpc.**:invoke:arg0.getMethodName()
```

Five colon-separated fields: `name:classPattern:methodName[:payloadChain[:payload|split]]`. Separate multiple probes with semicolons. Command-line probes use the exact same parser and validator as YAML files, so behavior is identical across both forms.

## Annotation Form

YAML definitions cover third-party frameworks whose source you cannot edit; annotations cover application-defined business dimensions—such as tenant, job type, or channel—that are invisible from outside the codebase.

```java
import io.vlinx.profiler.probe.api.VlxProbe;

@VlxProbe(name = "tenant", displayName = "By Tenant", split = true, payload = "tenantId")
public void handle(String tenantId, int items) { ... }

@VlxProbe(name = "billing", displayName = "Billing", payload = "plan")
public String charge(String plan, int items) { ... }
```

Depend on `vlx-probe-api.jar` (built under `dist/`) at compile time; it is **not required** on the runtime classpath. Its retention policy is `CLASS`, so it is written into bytecode without being loaded by the JVM while the agent reads it directly from class bytes. In Maven, declare it with `provided` scope:

```xml
<dependency>
  <groupId>io.vlinx.profiler</groupId>
  <artifactId>vlx-probe-api</artifactId>
  <scope>provided</scope>
</dependency>
```

Specify which packages to scan when attaching the agent:

```bash
-javaagent:vlx-agent.jar=annotations=com.example.**
```

An explicit package scope is mandatory; otherwise the agent would need to parse every loaded class in full during startup.

`payload` names a **parameter** and requires compiling with `-parameters`. If `-parameters` was not used, the agent notes this at startup and you can use index syntax (`payload = "arg0"`) instead. The referenced parameter must be a `String`.

When the agent is not attached, `@VlxProbe` has zero runtime effect—it is merely metadata in the class file.

## Guardrails

**Certain packages are hardcoded as non-instrumentable** and cannot be overridden by configuration: `java.`, `jdk.`, `sun.`, `com.sun.`, and `io.vlinx.profiler.`. Patterns reaching into these packages are rejected with an explanation.

This is a technical constraint, not merely a recommendation: JDK classes are loaded by the bootstrap class loader, which cannot see agent classes. Injected instrumentation code there triggers `NoClassDefFoundError` deep inside the JVM and can crash the process.

The package list filters **your patterns**, while actual instrumentability depends on **the class loader**: if a class's loader cannot reach the agent classpath, it cannot be instrumented. Both the bootstrap class loader (`java.base`, `javax.naming`, `javax.management`, etc.) and the platform class loader (`java.sql`, `javax.sql`, `javax.script`, etc.) cannot reach it. Classes skipped at this boundary are logged individually rather than silently ignored.

`javax.` is intentionally absent from the hardcoded blocklist because not all `javax.*` packages belong to the JDK—`javax.servlet` in Servlet 4 and earlier applications (Tomcat 9, Jetty 9, etc.) is loaded by the application class loader and can be instrumented normally.

**Instrumented class count is capped** at 5,000 by default (configurable via `maxprobeclasses=`). Upon reaching the cap, instrumentation stops and logs a warning naming the stopping class and how many classes were skipped. Broad patterns like `com.**` can match tens of thousands of classes, each requiring two bytecode passes and stack-map frame recomputation during startup.

**Custom probes share the same rate limiter as built-in probes**: 200,000 events per probe per thread per second by default (configurable via `maxeventspersecond=`). Dropped counts due to rate limiting are surfaced in the UI so throttled intervals are never mistaken for low traffic.

## Troubleshooting Silent Probes

An empty probe row in the UI looks identical to an undefined probe. Check the agent logs from top to bottom:

1. **Look for the "attached" log line.** If missing, the definition was not loaded—check the file path or YAML syntax errors (the log reports the line number).
2. **Look for a "no methods matched" warning.** Your `classes` pattern or `method` name did not match any loaded class or method.
3. **Look for "method skipped" warnings.** The payload extractor does not match the method signature; the log identifies the rule and method.
4. **Events appear in the UI, but payloads are empty.** Check the payload extraction failure counter and runtime error logs, which identify the failing step and class.
5. **Event counts are lower than expected.** Check the rate-limited drop counter.
6. **Look for "skipped class" class-loader warnings.** The target class is loaded by a loader that cannot see the agent; narrow `classes` to your application packages.

One more common caveat: **each class is instrumented by at most one probe.** If your pattern overlaps a built-in probe (for example, `org.h2.**` when the JDBC probe is active), the built-in probe claims those classes and your custom rule will not apply. Disable the overlapping built-in probe in `probes=` or use a non-overlapping class pattern.

## Examples

- `examples/acme/` — a custom RPC framework not covered by built-in probes, with `probes.yaml`
- `examples/acme-annotated/` — annotation-based usage with two distinct probes in one class
- `examples/CustomProbeDemo.java`, `examples/AnnotationProbeDemo.java` — runnable demo entrypoints
