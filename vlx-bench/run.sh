#!/usr/bin/env bash
#
# Build and run the benchmark suite in a single command.
#
# Usage:
#   ./vlx-bench/run.sh                       smoke profile (~10 min, verifies end-to-end pipeline)
#   ./vlx-bench/run.sh --profile=full        full profile (~1 hour, for formal benchmark numbers)
#
# Prerequisite: run ./build.sh native at the repository root first so dist/libvlxagent.{dylib,so} exists.

set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"

if [ ! -f "$ROOT/dist/libvlxagent.dylib" ] && [ ! -f "$ROOT/dist/libvlxagent.so" ]; then
    echo "Native agent library not found; run ./build.sh native in $ROOT first" >&2
    exit 1
fi

"$HERE/build.sh"
exec python3 "$HERE/driver/run_bench.py" "$@"
