# Connecting vlx to MCP: Driving Profiling Analysis from AI Agents

Created: 2026-09-02 15:50

Updated: 2026-12-31 15:52

The Model Context Protocol (MCP) defines a standard interface between AI clients and external tools. Connecting `vlx` to MCP allows an AI agent to open a snapshot, inspect automated diagnostics, and drill down into the underlying profiling views directly—without a human relaying data between tools.

## Running the MCP Server

```bash
java -jar dist/vlx-server.jar --mcp
```

In this mode, the server reads JSON-RPC requests from standard input and writes JSON-RPC responses to standard output. It does not start an HTTP listener or open a web UI.

Registering `vlx` in Claude Code:

```bash
claude mcp add vlx -- java -jar /absolute/path/to/dist/vlx-server.jar --mcp
```

After registration, `claude mcp list` reports `Connected` for the `vlx` entry.

## Protocol Version

Verified against the official MCP specification on 2026-09-02:

| Item | Value | Source |
|---|---|---|
| Current version | `2026-07-28` | <https://modelcontextprotocol.io/specification/versioning> |
| Schema constant | `LATEST_PROTOCOL_VERSION = "2026-07-28"` | `schema/2026-07-28/schema.ts` in `modelcontextprotocol/modelcontextprotocol` |
| JSON-RPC version | `2.0` | Same as above |
| Batch requests | Removed in `2025-06-18` | <https://modelcontextprotocol.io/specification/2025-06-18/changelog> |

**Protocol version `2026-07-28` removed the `initialize` handshake entirely.** Every request carries its own protocol version and capabilities under `_meta` (such as `io.modelcontextprotocol/protocolVersion`), and the server must implement `server/discover`. The specification refers to this generation as **modern**, and to `2025-11-25` and earlier handshake-based versions as **legacy**.

`vlx` supports both generations. The specification calls such implementations **dual-era** servers and recommends them as the safe default because deployed clients span both eras and supporting only one breaks compatibility for a large share of clients.

- Requests containing modern `_meta` metadata receive `2026-07-28` responses (with `resultType` in the result payload).
- Requests beginning with `initialize` switch to legacy mode and respond using the version requested by the client (supporting `2025-11-25` and `2025-06-18`).

## Available Tools

Eighteen tools are exposed, all backed by the server's existing endpoints. Invocations dispatch through the same in-process route table as the HTTP API, so numbers observed by the agent match the web UI exactly.

| Tool | Purpose |
|---|---|
| `open_snapshot` | Open a snapshot file and return its session ID |
| `list_sessions` / `close_session` | List open snapshot sessions / close a session |
| `session_overview` | Summary of captured data types and counts in the snapshot |
| **`diagnose`** | **Automated snapshot diagnosis**: four finding categories plus Leak Suspects and Heap Inspections |
| `diagnosis_detail` | Inspect a specific group of diagnosis findings |
| `cpu_hotspots` / `cpu_tree` | CPU Hot Spots and Call Tree |
| `heap_classes` / `heap_biggest_objects` / `heap_leaks` / `heap_inspections` | Four Heap Walker entry points (class histogram, biggest objects, Leak Suspects, Inspections) |
| `monitors_stats` | Lock contention statistics and deadlocks |
| `gc_events` | Garbage collection event details |
| `threads` / `thread_dumps` | Thread list and Thread Dumps |
| `probe_hotspots` | Probe Hot Spots grouped by SQL template |
| `traces` | Request Tracing spans and traces |

`diagnose` is the most important tool in the set. Instead of dumping a raw table, it returns a consolidated summary of what is wrong in the snapshot—each finding includes its criteria, supporting evidence, confidence level, and the next view to inspect. Exposing only low-level data endpoints would push the hardest analytical step back onto the agent.

## Implementation Notes

**Standard output is strictly reserved for protocol messages.** The specification states: "The server MUST NOT write anything to its `stdout` that is not a valid MCP message." Because the codebase logs to `System.out` in dozens of places, `--mcp` immediately redirects `System.out` to `stderr` while keeping a dedicated reference to the original stdout stream solely for MCP responses. Even a single stray log line breaks the transport and surfaces as a client parse error with no clear source. All logs go to `stderr`—the specification explicitly instructs clients not to treat `stderr` output as an error signal.

**The two error classes are kept strictly separate.** The specification distinguishes them so models can self-correct reliably:

- Unknown tool names or malformed requests -> JSON-RPC errors (such as `-32602`).
- Missing parameters, nonexistent sessions, or absent data categories in the snapshot -> normal tool results with `isError: true`, allowing the agent to read the error message and retry with corrected parameters.

**Each tool result wraps the endpoint's raw JSON in a single text content block.** Avoiding secondary formatting guarantees exact numerical parity between the UI and MCP clients.

## Verification

Verification is organized into three layers in the repository:

1. `tools/mcp_check.py` is a **standalone client** with no imports from the project codebase. It exercises both protocol eras against the specification—checking response shapes, separation of the two error classes, explicit rejection of batch requests, and clean stdout—and compares `diagnose` findings item-by-item against the `vprof diagnose` CLI. It also runs as part of the integration verification suite.
2. `McpServerTest` provides 14 in-process unit tests that run without spawning a subprocess, catching regressions immediately.
3. End-to-end verification in Claude Code via `claude mcp add`: confirming that the agent opens a snapshot, invokes `diagnose`, and reports findings along with their criteria and confidence levels.

To run the standalone check directly:

```bash
python3 tools/mcp_check.py dist/vlx-server.jar dist/vlx-cli.jar /path/to/snapshot.vlxsnap
```
