# Kubernetes and Container Attach Guide

- Created: 2026-10-07 18:00

- Updated: 2026-12-27 17:10

This document describes how `vlx-cli` attaches to JVMs running inside Kubernetes Pods (`--pod`) as well as Docker and Podman containers (`--docker`, `--podman`), covering file transport, in-pod live loopback relay, container runtime compatibility, and local `kind` cluster testing.

## Container Runtime Compatibility

Container attach has been verified across Kubernetes (`kind` v0.31.0 / `kubectl` v1.35.0) from Linux x86_64, macOS ARM64, and Windows x64 client hosts, as well as standalone Docker and Podman runtimes with `--network none`:

| Runtime | Offline Attach (with `tar`) | Offline Attach (without `tar`) | Live Relay Session | Notes |
| --- | --- | --- | --- | --- |
| Kubernetes (`kubectl`) | Supported | Supported (requires `sh`/`cat`) | Supported | Tested on default and secondary containers across Linux, macOS, and Windows clients |
| Docker (27.2.0 / 29.1.3) | Supported | Supported | Supported | Clean EOF exit leaves target JVM running |
| Podman 3.4.4 | Supported | Supported | Not supported | `podman exec -i` corrupts binary streams (`internal libpod error`); killed clients leave old relay helpers bound to the loopback port |
| Podman 4+ (verified on 6.1.4) | Supported | Supported | Supported | Clean binary round-trip over `podman exec -i`; note that abruptly killing `podman exec` can still leave an in-container process running |

### Tight Container Memory Limits

On containers constrained close to ~256 MiB (near `memory.max`), loading the native agent via `dlopen` can fail with `AgentLoadException: ... libvlxagent.so was not loaded` without a detailed HotSpot error message. To avoid this failure mode:

- The attach helper and container relay JVM run with a small heap, Serial GC, and C1-only compilation.
- The Linux native library strips debug symbols out of the runtime binary (reducing it to ~824 KiB).
- If loading still fails, `vlx-cli` inspects container cgroup memory metrics and reports a diagnostic hint.

### Windows Client Specifics

- **`kubectl cp` and drive letters.** On Windows, `kubectl cp` misinterprets local paths containing a drive letter (such as `D:\...`) as a Pod name. When a local path contains a drive letter, `vlx-cli` automatically switches to the `exec` streaming transport channel.
- **Argument quoting.** Java's `ProcessBuilder` on Windows does not escape double quotes inside command arguments, which can strip quotes or split paths containing spaces in `sh -c` scripts sent to a container. `vlx-cli` quotes arguments explicitly according to `CommandLineToArgvW` rules.
- **Windows `kubectl` wrapper.** `tools/k8s/kubectl_win.py` (wrapped as an executable via `tools/k8s/exec-shim`) mirrors `kubectl.sh` on Windows, honoring `VLX_K8S_KUBECTL`, `VLX_K8S_KUBECONFIG`, and the context defined in `cluster.env`.

## Transport and File Copy (`KubernetesTransport`)

`KubernetesTransport` transfers the native agent, optional Java agent, helper classes, and pulled snapshots using the following rules:

1. **Prefer `kubectl cp`.** Used by default whenever `tar` is available in the target container.
2. **Automatic fallback to `exec` streaming.** Triggered only when `kubectl cp` diagnostics explicitly indicate that `tar` is missing (or on Windows drive-letter paths). Uploads stream over non-TTY `stdin`, downloads stream over dedicated `stdout`, and `stderr` is always read separately.
3. **Minimal container requirements.** The fallback channel requires a POSIX shell (`sh`) and `cat`. Containers without `tar` are supported, but fully distroless containers lacking both `tar` and `sh`/`cat` are not.
4. **Bounded execution and atomic replacement.** Transfers enforce a 120-second timeout and cap captured diagnostics at 16 KiB. Uploads write to a temporary file first and rename into place; downloads write to a local temporary file and replace the destination only after verification, preserving any pre-existing local file on failure.
5. **Container PID semantics.** `--pid` always refers to the PID inside the target container namespace (commonly `1`), never a host PID. Only positive integers are accepted, and a missing Linux target never falls back to another JVM on `PATH`. Invalid Pod names, container names, or missing `exec` permissions fail fast during probing.

## Offline Attach Usage

```bash
java -jar /path/to/vlx-cli.jar attach --pod target-with-tar \
  --namespace vlx-profiler-test --container app --pid 1 \
  --kubectl /path/to/kubectl --duration 5s --pull /path/to/result.vlxsnap
```

Both default containers and explicit non-default containers (`--container <name>`) are supported, with or without `tar` installed in the image.

## Live Attach and In-Pod Loopback Relay

For live profiling, pass `--server 127.0.0.1:<agent-port> --token-file <0600-token-file>`:

- **Loopback relay over `exec`.** `vlx-cli` launches a lightweight Java 11 bytecode relay helper inside the Pod that forwards binary protocol frames over `exec` `stdin`/`stdout`. No reverse `kubectl port-forward` is used, and no agent port is published outside the Pod. `READY`/`CONNECTED` diagnostics are written strictly to `stderr`.
- **Lifecycle and timeouts.** `ContainerRelay.isRunning()` and `failure()` expose relay state to the CLI. Each wait for the agent is bounded to 30 seconds, and the post-disconnect retry window is bounded to 120 seconds before stopping cleanly.
- **Handshake authentication.** The relay inspects the initial `WELCOME` handshake. Authentication rejection terminates immediately with sanitized diagnostics (never echoing arbitrary server text). Only an accepted handshake resets the recovery window, preventing raw TCP connects from extending retries indefinitely.
- **Session boundaries on reconnect and server restart.**
  - Closing the relay cleanly (for example, via `stdin` EOF) leaves the target application JVM running undisturbed.
  - If a relay disconnects and reconnects, a new live session is created with a clean boundary: the original session is preserved, and prior CPU, heap, thread dump, and bookmark records are not replayed into the new session.
  - Restarting the analysis server rotates its default authentication token; the old agent is rejected and the CLI exits until re-attached with the new token.
- **Remote permissions and cleanup.**
  - Remote working directories are created with mode `0700`; remote JARs and token files use mode `0600`.
  - The native shared library remains on disk while still mapped by the target JVM, and any optional Java agent JAR remains until target exit to support lazy class loading. Relay helpers and token files are removed on disconnect or exit.

### Native and Java Agent Options

`vlx-cli` supports attaching both the native agent and an optional Java agent in a single operation:

- `--option KEY=value` (repeatable): passed to the native agent.
- `--java-agent <path>` and `--java-option KEY=value` (repeatable): loads the Java agent via the same Attach VM after native bridge initialization. `--java-option` requires `--java-agent`.
- Connection and authentication parameters are managed exclusively via dedicated flags (`--server`, `--token-file`).
- Unknown options are never silently ignored: passing a Java-agent-only option such as `trace=true` to the native agent fails fast.
- For production probe attachment, a typical combination is native options `cpu=false`, `telemetry=true`, `probes=true`, `probestack=0` paired with Java agent options `trace=true` (or `trace=false`), `traceinject=off`, `probes=grpc:grpcclient`.
- In the remote attach API, omitting `Request.javaAgentOptions` preserves shared-option behavior; providing an explicit string (including an empty string) scopes those options exclusively to the Java agent, loaded after the native agent.

## Local `kind` Verification Cluster

The repository includes scripts under `tools/k8s/` for running end-to-end Kubernetes attach verification against a local single-node `kind` cluster.

### Configuration and Pinned Components

The configuration template lives at `tools/k8s/cluster.env`. Copy it to your cluster runtime directory before installation; cluster scripts refuse to overwrite an existing mismatched config or randomize ports on startup.

| Setting | Reference Value |
| --- | --- |
| Cluster / kubectl context | `vlx-profiler-test` / `kind-vlx-profiler-test` |
| `kind` | `v0.31.0` (verified by SHA-256) |
| `kubectl` | `v1.35.0` (verified by SHA-256) |
| Node image | `kindest/node:v1.35.0@sha256:452d707d4862f52530247495d180205e029056831160e22870e37e3f6c1ac31f` |
| Host Kubernetes API | `127.0.0.1:44498` |
| Analysis server HTTP / agent ports | `44499` / `44500` |
| Target fixture HTTP port | `127.0.0.1:44501` |
| Internal cluster component ports | `28041–28053` (plus in-node API `6443` and cluster DNS `53`) |
| `kubeconfig` permissions | `0600` (never commit kubeconfigs or tokens to the repository) |

References for `kind` configuration and pinned versions:

- [kind Configuration Documentation](https://kind.sigs.k8s.io/docs/user/configuration/)
- [kind v0.31.0 Release Notes](https://github.com/kubernetes-sigs/kind/releases/tag/v0.31.0)
- [kind v0.31.0 Internal Constants](https://github.com/kubernetes-sigs/kind/blob/v0.31.0/pkg/cluster/internal/providers/common/constants.go)

### Docker Modes and Internal DNS Note

- **System Docker mode (`VLX_K8S_DOCKER_MODE=system`).** Reuses the host Docker daemon without starting or stopping it. Only cluster nodes and networks carrying `io.x-k8s.kind.cluster` / `io.vlinx.profiler.k8s` labels are created or deleted, using a non-overlapping node network (for example, `192.168.250.0/24`).
- **Dedicated Docker daemon mode (`VLX_K8S_DOCKER_MODE=dedicated`).** Runs an isolated Docker daemon (`daemon.sh`) with a separate `data-root`, Unix socket, and dedicated bridge subnet so the host's system Docker and existing containers remain untouched.
- **Docker built-in DNS loopback ports.** Inside the `kind` node container, Docker NATs cluster DNS port `53` to ephemeral loopback ports on `127.0.0.11` (see Docker 29.1.3 [`sandbox_dns_unix.go`](https://github.com/moby/moby/blob/docker-v29.1.3/daemon/libnetwork/sandbox_dns_unix.go#L78) and [`resolver_unix.go`](https://github.com/moby/moby/blob/docker-v29.1.3/daemon/libnetwork/resolver_unix.go#L34)). These listeners exist solely on loopback inside the node container, are unreachable from the host or LAN, and may change when a node is recreated.

### Cluster Lifecycle Commands

```bash
VLX_K8S_CONFIG=/path/to/cluster.env tools/k8s/cluster.sh install
tools/k8s/cluster.sh start
tools/k8s/cluster.sh status
tools/k8s/cluster.sh stop
tools/k8s/cluster.sh restart
```

- `start` reuses an existing cluster node if present or creates a single-node cluster from the pinned configuration, waiting up to 180 seconds for node Ready, API `/readyz`, and CoreDNS.
- `stop` stops only the labeled cluster node container (and `daemon.sh stop` can release dedicated daemon memory if desired).
- `rebuild` deletes all data inside the test cluster and recreates it from scratch.
- `uninstall` removes only the dedicated test cluster, generated kind config, and test kubeconfig without running `docker prune`, touching other clusters, or altering the user's default kubeconfig/context.
- For remote analysis hosts, `tools/k8s/tunnel.sh` (or `tools/k8s/with-api-tunnel.py` for bounded single-command checks) creates a loopback-only SSH tunnel to the API port and cleans up by PID when done.

## JDK 21 Test Fixtures and Verification Scripts

`tools/k8s/fixtures/` provides a self-contained JDK 21 target application with no external Java dependencies, built on a pinned Linux amd64 Temurin `21.0.9_10-jdk-jammy` base image (`tools/k8s/target-image.env`). Two variants are produced (`with-tar` and `without-tar`), each deployed as a dual-container Pod (`app` and `secondary`) exposing CPU workload, exception generation, controllable retained objects, and the `io.vlinx.profiler.test:type=PodTarget` MBean. No agent is pre-installed in the image.

Verification scripts under `tools/k8s/`:

- `targets.sh build <sha>` / `targets.sh apply <sha> [http|probes]` / `targets.sh cleanup`: builds and loads both fixture images, deploys Pods (using `probes` mode to reserve port `44501` for the secondary container's gRPC fixture while keeping `app` running as a worker), and removes the test namespace.
- `prepare-group.py`: recreates fresh Pods before each test group (`copy`, `offline`, `errors`, `liveEOF`, `newdata-recovery`, `server-restart`, `target-exit`, `auth`, `no-server`, `probes`) so no group inherits a PID 1 that already has an agent loaded.
- `check-copy.py`: verifies 0-byte and 65,536-byte transfers, paths with spaces and special characters, SHA-256 digests, and `0600` permissions across default, explicit `app`, and `secondary` containers on both Pods, then cleans up temporary directories.
- `check-offline.py`: exercises all six Pod/container combinations for offline attach and validates the pulled snapshots.
- `check-errors.py`: provisions a temporary ServiceAccount/RBAC without `pods/exec` permission, verifies accurate error reporting, and removes the RBAC objects afterward.
- `check-live.py`, `check-target-exit.py`, `check-auth.py`: verify live snapshot saving, EOF handling, reconnect session boundaries, server token rotation, invalid-token rejection within 20 seconds, target JVM survival on relay close, and working-directory cleanup on target exit.
- `prepare-probes.py` and `check-probes.py`: attach native and Java agents to an isolated JVM inside the `secondary` container to verify gRPC client/server probes, callback exceptions with tracing disabled, and classloader probes across live pagination, saved snapshots, exit snapshots, and CLI output.
- `pod_helper_audit.py`: wraps live/auth/probe checks to record each relay helper's PID and token permissions, then verifies via `/proc` that helper processes have actually exited and temporary credentials are removed.
