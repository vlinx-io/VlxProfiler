# Custom Probe Example Targets

- Created: 2026-08-30 23:10
- Updated: 2026-12-27 16:58

This directory contains a lightweight RPC framework unknown to built-in probes, along with two batch jobs. It demonstrates that **users can observe custom frameworks via external probe definitions without modifying the profiler agent**.

## Why Not Use a Full RPC Framework (e.g., Dubbo)?

Pulling in a full framework adds tens of megabytes of dependencies, whereas this example only needs the essential shape: an unrecognized framework where invocation objects expose metadata getters and the execution layer performs a real synchronous round trip.

This small framework executes real network I/O rather than mock stubs: `AcmeServer` binds a real TCP listener, `Codec` serializes and deserializes frames, and `AcmeInvoker.invoke` writes a request and blocks until the server replies.

A real round trip is essential. The most common mistake when defining custom probes is intercepting the wrong layer -- for instance, intercepting a method that only buffers a request or returns a lazy iterator, which reports hundreds of nanoseconds and misses the actual network wait.

## Running the YAML Probe Example

```bash
export JAVA_HOME=/path/to/jdk-21
"$JAVA_HOME/bin/javac" -d /tmp/acme $(find examples/acme -name '*.java') \
    examples/CustomProbeDemo.java

"$JAVA_HOME/bin/java" \
    -agentpath:dist/libvlxagent.dylib=cpu=true,sampler=signal,interval=10ms,output=/tmp/acme.vlxsnap \
    -javaagent:dist/vlx-agent.jar=probefile=examples/acme/probes.yaml \
    -cp /tmp/acme CustomProbeDemo 18787
```

The argument is the TCP port for `AcmeServer` (defaults to `18787`, listening strictly on `127.0.0.1`).

## Expected Results

The demo runs 20 nightly report jobs (1 list call + 3 point lookups each), 30 cleanup jobs (1 delete call each), and 15 direct RPC calls outside any job context:

| Group | Count |
|---|---|
| `listOrders` | 20 |
| `getOrder` | 60 |
| `purgeExpired` | 30 |
| `getUser` | 15 |
| Nightly Report (split) | 20 (with 80 attributed RPC calls) |
| Expired Cleanup (split) | 30 (with 30 attributed RPC calls) |

The 15 direct calls should appear under the unattributed bucket rather than under any job. Average `getOrder` latency should be on the order of tens of microseconds for a real loopback round trip; sub-microsecond numbers indicate that the probe intercepted the wrong layer.

## Annotation-Based Probe Example

`TenantGateway` in `examples/acme-annotated/` annotates two methods in the same class -- one splitting probe (`By Tenant`) and one payload-recording probe (`Billing`) -- to verify that per-class instrumentation preserves distinct probe IDs for multiple annotated methods in a single class.

```bash
"$JAVA_HOME/bin/javac" -parameters -cp dist/vlx-probe-api.jar -d /tmp/anno \
    $(find examples/acme examples/acme-annotated -name '*.java') \
    examples/AnnotationProbeDemo.java

"$JAVA_HOME/bin/java" \
    -agentpath:dist/libvlxagent.dylib=cpu=true,sampler=signal,interval=10ms,output=/tmp/anno.vlxsnap \
    -javaagent:dist/vlx-agent.jar=annotations=com.acme.tenant.** \
    -cp /tmp/anno AnnotationProbeDemo 18790
```

The `-parameters` compiler flag is required: `@VlxProbe(payload = ...)` references method parameter names. Without `-parameters`, parameter names are absent from bytecode, and the agent logs a warning at startup and falls back to omitting payload descriptions.

With 3 tenants running 10 rounds each, the UI should show 10 invocations each for `tenant-0`, `tenant-1`, and `tenant-2`, 30 total `Billing` events, and 10 `Billing` events attributed under each tenant split context.
