# Upstream OTLP `.proto` Definitions

This directory contains unmodified OpenTelemetry protobuf message definitions.
OTLP export verification uses `protoc` with these `.proto` files to decode the
binary output produced by `vlx export --view cpu-profile` — decoding cleanly
against the official schema proves format compatibility rather than relying
solely on our own reader.

## Source

- Upstream repository: https://github.com/open-telemetry/opentelemetry-proto
- Tag: **v1.11.0** (released 2026-07-21)
- Fetched: 2026-09-02

| File | Upstream URL |
| --- | --- |
| `opentelemetry/proto/profiles/v1development/profiles.proto` | https://raw.githubusercontent.com/open-telemetry/opentelemetry-proto/v1.11.0/opentelemetry/proto/profiles/v1development/profiles.proto |
| `opentelemetry/proto/common/v1/common.proto` | https://raw.githubusercontent.com/open-telemetry/opentelemetry-proto/v1.11.0/opentelemetry/proto/common/v1/common.proto |
| `opentelemetry/proto/resource/v1/resource.proto` | https://raw.githubusercontent.com/open-telemetry/opentelemetry-proto/v1.11.0/opentelemetry/proto/resource/v1/resource.proto |

All three files carry their original Apache 2.0 license headers, matching this
project's license.

## Why `v1development`

Profiles is the newest OTLP signal, and as of `v1.11.0` it still lives under
`v1development` rather than `v1`. The corresponding specification document
(`specification/profiles/README.md` in `opentelemetry-specification` v1.60.0)
marks its status as Alpha. **Field names and wire numbers may still change**, so
exported OTLP profile files are intended for current consumers rather than
long-term archival storage.

## Writing to a File

The core OTLP specification lives in `docs/specification.md` of the
`opentelemetry-proto` repository (`specification/protocol/otlp.md` in the spec
repository is only a redirect) and defines gRPC and HTTP transports rather than
file output. `specification/protocol/file-exporter.md` specifies file output for
`TracesData`, `MetricsData`, and `LogsData`, **without mentioning `ProfilesData`**.

The basis for serializing directly to a file comes from the comment on
`ProfilesData` in `profiles.proto`:

> ProfilesData represents the profiles data that can be stored in persistent storage,
> OR can be embedded by other protocols that transfer OTLP profiles data but do not
> implement the OTLP protocol.

Accordingly, `vlx export --view cpu-profile` writes a raw `ProfilesData`
protobuf message with no outer envelope.

## Usage

```sh
protoc --decode=opentelemetry.proto.profiles.v1development.ProfilesData \
       -I tools/otlp-proto \
       tools/otlp-proto/opentelemetry/proto/profiles/v1development/profiles.proto \
       < cpu.otlp.pb
```
