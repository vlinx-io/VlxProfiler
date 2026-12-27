#!/usr/bin/env python3
"""Verify that web UI sources on disk match a pinned Git commit for standard and read-only archive builds."""

import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys

root = Path(sys.argv[1]).resolve()
source = sys.argv[2]
if not re.fullmatch(r"[0-9a-f]{40}", source):
    raise SystemExit("VLX_BUILD_SOURCE_SHA must be a full 40-character Git commit SHA.")
repository = subprocess.check_output(["git", "-C", str(root), "rev-parse", "--show-toplevel"], text=True).strip()
tree = subprocess.check_output(["git", "-C", repository, "ls-tree", "--full-tree", "-r", "-z", source, "--", "vlx-web"])
expected = set()
for entry in tree.split(b"\0"):
    if not entry:
        continue
    metadata, name = entry.split(b"\t", 1)
    mode, kind, blob = metadata.decode().split()
    relative = name.decode()
    expected.add(relative)
    path = root / relative
    if kind != "blob" or not path.exists():
        raise SystemExit("Pinned web source file is missing: " + relative)
    content = os.readlink(path).encode() if mode == "120000" else path.read_bytes()
    actual = hashlib.sha1(b"blob " + str(len(content)).encode() + b"\0" + content).hexdigest()
    if actual != blob:
        raise SystemExit("Web source on disk does not match pinned commit: " + relative)
if not expected:
    raise SystemExit("Pinned commit contains no web sources; build aborted.")
for folder in ("src", "public"):
    for path in (root / "vlx-web" / folder).rglob("*"):
        if path.is_file() and path.relative_to(root).as_posix() not in expected:
            raise SystemExit("Web source directory contains untracked file: " + str(path.relative_to(root)))
output = root / "target/web-build-source.json"
output.parent.mkdir(parents=True, exist_ok=True)
result = {"sourceSha": source, "validatedSourceFiles": len(expected),
          "buildRoot": str(root), "VITE_SOURCE_SHA": source, "VITE_USE_MOCK": "0"}
output.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
print(json.dumps(result))
