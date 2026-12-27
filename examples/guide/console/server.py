#!/usr/bin/env python3
"""Backend for the example web console: run vlx or JProfiler scenarios, verify findings,
and compare overhead from the browser.

Uses only the Python standard library with zero external dependencies. Actual execution
is delegated to the four scripts under examples/guide; this server handles job queuing,
live log streaming, and structured result extraction.

All jobs share the example service port, so only one job runs at a time while others queue.
"""

import http.server
import json
import os
import re
import signal
import subprocess
import sys
import threading
import time
import urllib.request
import uuid
from pathlib import Path

CONSOLE_DIR = Path(__file__).resolve().parent
GUIDE_DIR = CONSOLE_DIR.parent
REPO_ROOT = GUIDE_DIR.parent.parent
WEB_DIR = CONSOLE_DIR / "web"
SOURCE_DIR = GUIDE_DIR / "src" / "main" / "java" / "guide"
WORK = Path(os.environ.get("GUIDE_WORK", str(Path.home() / "Temp" / "vlx-guide")))
JOBS_DIR = WORK / "console" / "jobs"
PORT = int(os.environ.get("GUIDE_CONSOLE_PORT", "19893"))
VIEWER_PORT = int(os.environ.get("GUIDE_VIEWER_PORT", "19894"))

ANSI = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]")

# Scenario descriptions aligned with Section 5 of examples/guide/README.md
SCENARIOS = [
    {
        "id": "cpu", "title": "CPU Hot Spot", "source": "PriceCalculator.java",
        "problem": "Price calculation recompiles a regular expression on every loop iteration",
        "expected": "Top Hot Spots are java.util.regex.Pattern methods called from PriceCalculator.total.",
        "vlxPages": [["cpu/hotspots", "Hot Spots"], ["cpu/tree", "Call Tree"], ["cpu/flame", "Flame Graph"]],
        "jprofilerViews": "CPU views → Hot spots; then switch to Call tree and expand along PriceCalculator.total",
        "jprofilerMode": "offline",
    },
    {
        "id": "leak", "title": "Memory Leak", "source": "SessionCache.java",
        "problem": "Session cache inserts entries without eviction, causing unbounded heap growth",
        "expected": "SessionCache$Session instance count matches the login count, and byte[] consumes most of the heap.",
        "vlxPages": [["heap/dominators", "Dominator Tree"], ["heap/classes", "Class Histogram"], ["heap/walker", "Heap Walker"]],
        "jprofilerViews": "Open jp-leak.hprof → Heap walker → Biggest objects",
        "jprofilerMode": "offline",
    },
    {
        "id": "lock", "title": "Lock Contention", "source": "Inventory.java",
        "problem": "Inventory deduction uses a single global lock and sleeps while holding it",
        "expected": "A single java.lang.Class lock blocks almost all request threads at Inventory.reserve.",
        "vlxPages": [["monitors", "Monitors"]],
        "jprofilerViews": "Monitors & locks → Locking history graph and Monitor usage statistics",
        "jprofilerMode": "attach",
    },
    {
        "id": "deadlock", "title": "Deadlock", "source": "TransferService.java",
        "problem": "Two opposing transfers acquire locks in opposite orders and wait on each other",
        "expected": "Two request threads each hold one TransferService$Account lock while waiting for the other.",
        "vlxPages": [["monitors", "Monitors"], ["threads/dumps", "Thread Dumps"]],
        "jprofilerViews": "Monitors & locks → Current locking graph",
        "jprofilerMode": "attach",
    },
    {
        "id": "nplusone", "title": "N+1 Queries", "source": "OrderRepository.java",
        "problem": "Order report queries the order list, then queries the customer once per row",
        "expected": "select name from customer where id = ? executes 50 times per /orders/report request.",
        "vlxPages": [["probes", "Probes"]],
        "jprofilerViews": "Databases → JDBC → Hot spots; JEE & Probes → HTTP server",
        "jprofilerMode": "offline",
    },
    {
        "id": "exceptions", "title": "Excessive Exceptions", "source": "QuantityParser.java",
        "problem": "Quantity parsing relies on exceptions for normal control flow",
        "expected": "NumberFormatException is thrown from Integer.parseInt at a rate proportional to the request count.",
        "vlxPages": [["exceptions", "Exceptions"]],
        "jprofilerViews": "JVM probes → Exceptions",
        "jprofilerMode": "offline",
    },
    {
        "id": "gc", "title": "GC Pressure", "source": "ReportExporter.java",
        "problem": "Report export allocates large volumes of short-lived temporary objects",
        "expected": "GC pause time accounts for a high fraction of capture duration, with allocation Hot Spots in ReportExporter.export.",
        "vlxPages": [["gc", "GC Activity"], ["memory/hotspots", "Allocation Hot Spots"]],
        "jprofilerViews": "JVM probes → Garbage collector; Live memory → Allocation hot spots",
        "jprofilerMode": "offline",
    },
    {
        "id": "starvation", "title": "Thread Pool Starvation", "source": "OrderPipeline.java",
        "problem": "Tasks on a thread pool submit subtasks to the same pool and block waiting for results",
        "expected": "Both order-pool threads are stuck waiting with their stack stopped at FutureTask.get.",
        "vlxPages": [["threads", "Threads"], ["threads/dumps", "Thread Dumps"]],
        "jprofilerViews": "Threads → Thread history, inspecting order-pool thread states",
        "jprofilerMode": "offline",
    },
    {
        "id": "all", "title": "Combined Issues", "source": None,
        "problem": "All seven issues except deadlock running concurrently",
        "expected": "diagnose simultaneously reports lock contention, N+1 queries, thread pool starvation, and Leak Suspects.",
        "vlxPages": [["cpu/hotspots", "Hot Spots"], ["probes", "Probes"], ["monitors", "Monitors"]],
        "jprofilerViews": "Inspect the corresponding views for each individual scenario",
        "jprofilerMode": "offline",
    },
]
SCENARIO_IDS = [s["id"] for s in SCENARIOS]
COMPARE_SCENARIOS = ["cpu", "nplusone", "exceptions", "gc"]
TERMINAL = {"done", "passed", "failed", "cancelled", "interrupted"}


def now():
    return time.time()


class Job:
    """A single run: capturing a scenario with one tool, running verification, or comparing overhead."""

    def __init__(self, kind, params, job_id=None):
        self.id = job_id or time.strftime("%Y%m%d-%H%M%S-") + uuid.uuid4().hex[:4]
        self.kind = kind
        self.params = params
        self.status = "queued"
        self.created = now()
        self.started = None
        self.finished = None
        self.exit_code = None
        self.result = {}
        self.lines = []
        self.cond = threading.Condition()
        self.proc = None
        self.cancel_requested = False

    @property
    def log_path(self):
        return JOBS_DIR / f"{self.id}.log"

    def to_dict(self, with_lines=False):
        d = {
            "id": self.id, "kind": self.kind, "params": self.params, "status": self.status,
            "created": self.created, "started": self.started, "finished": self.finished,
            "exitCode": self.exit_code, "result": self.result,
        }
        if with_lines:
            d["lines"] = self.lines
        return d

    def save(self):
        JOBS_DIR.mkdir(parents=True, exist_ok=True)
        tmp = JOBS_DIR / f"{self.id}.json.tmp"
        tmp.write_text(json.dumps(self.to_dict(), ensure_ascii=False), encoding="utf-8")
        tmp.replace(JOBS_DIR / f"{self.id}.json")

    def command(self):
        p = self.params
        if self.kind == "vlx":
            return ["zsh", str(GUIDE_DIR / "run-vlx.zsh"), p["scenario"], str(p["seconds"])]
        if self.kind == "jprofiler":
            return ["zsh", str(GUIDE_DIR / "run-jprofiler.zsh"), p["scenario"], str(p["seconds"])]
        if self.kind == "verify":
            return ["zsh", str(GUIDE_DIR / "verify.zsh"), *p["scenarios"], "--seconds", str(p["seconds"])]
        if self.kind == "compare":
            return ["zsh", str(GUIDE_DIR / "compare-overhead.zsh"), *p["scenarios"],
                    "--rounds", str(p["rounds"]), "--seconds", str(p["seconds"])]
        raise ValueError(self.kind)


class JobStore:
    def __init__(self):
        self.jobs = {}
        self.order = []
        self.queue = []
        self.lock = threading.Lock()
        self.wake = threading.Condition(self.lock)
        self._load()
        threading.Thread(target=self._worker, name="job-runner", daemon=True).start()

    def _load(self):
        JOBS_DIR.mkdir(parents=True, exist_ok=True)
        for f in sorted(JOBS_DIR.glob("*.json")):
            try:
                d = json.loads(f.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                continue
            job = Job(d["kind"], d["params"], d["id"])
            job.status = d["status"]
            job.created, job.started, job.finished = d["created"], d["started"], d["finished"]
            job.exit_code, job.result = d.get("exitCode"), d.get("result") or {}
            if job.status not in TERMINAL:
                # Jobs left unfinished when the console last exited no longer have live processes
                job.status = "interrupted"
                job.finished = job.finished or now()
                job.save()
            if job.log_path.exists():
                job.lines = job.log_path.read_text(encoding="utf-8", errors="replace").splitlines()
            self.jobs[job.id] = job
            self.order.append(job.id)

    def submit(self, kind, params):
        job = Job(kind, params)
        job.save()
        with self.lock:
            self.jobs[job.id] = job
            self.order.append(job.id)
            self.queue.append(job.id)
            self.wake.notify_all()
        return job

    def list(self):
        with self.lock:
            return [self.jobs[i] for i in reversed(self.order)]

    def get(self, job_id):
        return self.jobs.get(job_id)

    def running(self):
        with self.lock:
            return next((j for j in self.jobs.values() if j.status == "running"), None)

    def queued_count(self):
        with self.lock:
            return len(self.queue)

    def cancel(self, job):
        with self.lock:
            if job.id in self.queue:
                self.queue.remove(job.id)
                job.status = "cancelled"
                job.finished = now()
                job.save()
                self._notify(job)
                return
        if job.status == "running" and job.proc is not None:
            job.cancel_requested = True
            try:
                os.killpg(job.proc.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass

    def _notify(self, job):
        with job.cond:
            job.cond.notify_all()

    def _worker(self):
        while True:
            with self.lock:
                while not self.queue:
                    self.wake.wait()
                job = self.jobs[self.queue.pop(0)]
            self._run(job)

    def _run(self, job):
        job.status = "running"
        job.started = now()
        job.save()
        self._notify(job)
        env = dict(os.environ, TERM="dumb")
        with open(job.log_path, "w", encoding="utf-8") as log:
            try:
                job.proc = subprocess.Popen(
                    job.command(), cwd=str(GUIDE_DIR), env=env, stdout=subprocess.PIPE,
                    stderr=subprocess.STDOUT, start_new_session=True)
            except OSError as e:
                self._append(job, log, f"Failed to start job: {e}")
                job.exit_code = -1
            else:
                for raw in job.proc.stdout:
                    line = ANSI.sub("", raw.decode("utf-8", errors="replace").rstrip("\n"))
                    self._append(job, log, line)
                job.exit_code = job.proc.wait()
        job.finished = now()
        job.result = parse_result(job)
        if job.cancel_requested:
            job.status = "cancelled"
        elif job.kind == "verify":
            job.status = "passed" if job.exit_code == 0 else "failed"
        else:
            job.status = "done" if job.exit_code == 0 else "failed"
        job.proc = None
        job.save()
        self._notify(job)

    def _append(self, job, log, line):
        log.write(line + "\n")
        log.flush()
        with job.cond:
            job.lines.append(line)
            job.cond.notify_all()


RESULT_RE = re.compile(r"^RESULT (.+)$")
VERDICT_RE = re.compile(r"^(PASS|FAIL|SKIP)\s+(\S+)\s+(\S+)\s+(.+)$")


def parse_result(job):
    lines = job.lines
    result = {}
    for line in lines:
        m = RESULT_RE.match(line)
        if m:
            metrics = dict(kv.split("=", 1) for kv in m.group(1).split() if "=" in kv)
            result["metrics"] = metrics
        m = re.search(r"Snapshot:\s*(\S+\.(?:vlxsnap|jps))", line)
        if m:
            result["snapshot"] = m.group(1)
        m = re.search(r"Heap dump:\s*(\S+\.hprof)", line)
        if m:
            result["hprof"] = m.group(1)
        m = re.match(r"^(?:Error|FAIL):\s*(.+)$", line)
        if m:
            result["error"] = m.group(1)

    if job.kind in ("vlx", "jprofiler"):
        # Lines between the Snapshot announcement and the viewer hint hold the script's analysis output
        start = next((i for i, l in enumerate(lines) if "Snapshot:" in l), None)
        if start is not None:
            body = []
            for l in lines[start + 1:]:
                if any(k in l for k in ("View in browser", "Open in browser", "Open in JProfiler")):
                    break
                body.append(l)
            result["analysis"] = "\n".join(body).strip("\n")
    if job.kind == "verify":
        rows = []
        for line in lines:
            m = VERDICT_RE.match(line)
            if m:
                rows.append({"verdict": m.group(1), "scenario": m.group(2), "tool": m.group(3), "desc": m.group(4)})
        result["rows"] = rows
    if job.kind == "compare":
        report = next((re.search(r"Results saved to (\S+\.md)", l).group(1) for l in lines
                       if re.search(r"Results saved to (\S+\.md)", l)), None)
        table = []
        if report and Path(report).exists():
            for row in Path(report).read_text(encoding="utf-8").splitlines():
                cells = [c.strip() for c in row.strip().strip("|").split("|")]
                if len(cells) == 6 and cells[0] in COMPARE_SCENARIOS:
                    table.append(dict(zip(["scenario", "baseline", "vlx", "jprofiler", "vlxOverhead", "jprofilerOverhead"], cells)))
            result["report"] = report
        result["table"] = table
        load = next((l for l in lines if "Current load:" in l), None)
        if load:
            result["load"] = load.split("Current load:", 1)[1].split("(", 1)[0].strip()
    return result


def find_java():
    """Select the JDK using the guide scripts' own rules so console and scripts match."""
    try:
        out = subprocess.run(["zsh", "-c", f"source {GUIDE_DIR / 'lib.zsh'}; find_java; print -r -- $JAVA"],
                             capture_output=True, text=True, timeout=60)
        path = out.stdout.strip().splitlines()[-1] if out.stdout.strip() else ""
        return path if path and os.path.exists(path) else None
    except (OSError, subprocess.TimeoutExpired, IndexError):
        return None


def find_jprofiler():
    for home in [os.environ.get("JPROFILER_HOME"), "/Applications/JProfiler.app/Contents/Resources/app",
                 "/opt/jprofiler16", str(Path.home() / "jprofiler16")]:
        if home and (Path(home) / "bin").is_dir():
            return home
    return None


class Viewer:
    """Starts a single shared vlx-server on demand to open snapshots in the vlx UI."""

    def __init__(self, java):
        self.java = java
        self.proc = None
        self.lock = threading.Lock()

    def base(self):
        return f"http://127.0.0.1:{VIEWER_PORT}"

    def _alive(self):
        try:
            with urllib.request.urlopen(self.base() + "/api/sessions", timeout=1) as r:
                return r.status == 200
        except OSError:
            return False

    def open(self, snapshot):
        with self.lock:
            if not self._alive():
                if not self.java:
                    raise RuntimeError("No usable JDK found")
                log = open(WORK / "console" / "viewer.log", "w")
                self.proc = subprocess.Popen(
                    [self.java, "-Djava.net.preferIPv4Stack=true", "-jar", str(REPO_ROOT / "dist" / "vlx-server.jar"),
                     "--port", str(VIEWER_PORT), "--no-browser"],
                    cwd=str(REPO_ROOT), stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
                for _ in range(80):
                    if self._alive():
                        break
                    time.sleep(0.25)
                else:
                    raise RuntimeError("vlx-server failed to start; see log at " + str(WORK / "console" / "viewer.log"))
            # Re-running a scenario overwrites the snapshot file; close and reopen stale sessions
            mtime_ms = os.path.getmtime(snapshot) * 1000
            with urllib.request.urlopen(self.base() + "/api/sessions", timeout=5) as r:
                for s in json.load(r):
                    if s.get("path") != snapshot:
                        continue
                    if s.get("openedAt", 0) >= mtime_ms:
                        return f"{self.base()}/s/{s['id']}"
                    req = urllib.request.Request(f"{self.base()}/api/sessions/{s['id']}", method="DELETE")
                    urllib.request.urlopen(req, timeout=10).close()
            req = urllib.request.Request(self.base() + "/api/sessions/open",
                                         data=json.dumps({"path": snapshot}).encode(), method="POST")
            with urllib.request.urlopen(req, timeout=120) as r:
                return f"{self.base()}/s/{json.load(r)['id']}"

    def stop(self):
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()


STORE = None
VIEWER = None
ENV = {}


def latest_by_tool():
    """Most recent run for each scenario and tool, used by the home matrix."""
    latest = {}
    for job in STORE.list():
        if job.kind in ("vlx", "jprofiler"):
            key = f"{job.params['scenario']}:{job.kind}"
            latest.setdefault(key, job.to_dict())
    return latest


class Handler(http.server.BaseHTTPRequestHandler):
    server_version = "GuideConsole/1.0"

    def log_message(self, fmt, *args):
        pass

    # ---------- Response helpers ----------
    def send_json(self, data, status=200):
        body = json.dumps(data, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def send_error_json(self, status, message):
        self.send_json({"error": message}, status)

    def read_json(self):
        length = int(self.headers.get("Content-Length") or 0)
        if not length:
            return {}
        try:
            return json.loads(self.rfile.read(length).decode("utf-8"))
        except ValueError:
            return {}

    def send_file(self, path, content_type):
        body = path.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        self.wfile.write(body)

    # ---------- Routing ----------
    def do_GET(self):
        path = self.path.split("?", 1)[0]
        if path.startswith("/api/"):
            return self.api_get(path)
        types = {".js": "text/javascript; charset=utf-8", ".css": "text/css; charset=utf-8",
                 ".svg": "image/svg+xml", ".html": "text/html; charset=utf-8"}
        candidate = (WEB_DIR / path.lstrip("/")).resolve()
        if path != "/" and candidate.is_file() and WEB_DIR in candidate.parents:
            return self.send_file(candidate, types.get(candidate.suffix, "application/octet-stream"))
        # Serve index.html for all client-side routes so refresh and direct URLs load cleanly
        return self.send_file(WEB_DIR / "index.html", types[".html"])

    def do_POST(self):
        path = self.path.split("?", 1)[0]
        body = self.read_json()
        if path == "/api/jobs":
            return self.create_job(body)
        m = re.fullmatch(r"/api/jobs/([\w-]+)/cancel", path)
        if m:
            job = STORE.get(m.group(1))
            if not job:
                return self.send_error_json(404, "Run not found")
            STORE.cancel(job)
            return self.send_json({"ok": True})
        if path == "/api/open/vlx":
            snap = body.get("path", "")
            if not snap.endswith(".vlxsnap") or not os.path.exists(snap):
                return self.send_error_json(400, "Snapshot file not found: " + snap)
            try:
                return self.send_json({"url": VIEWER.open(snap)})
            except (RuntimeError, OSError) as e:
                return self.send_error_json(500, str(e))
        if path == "/api/open/jprofiler":
            snap = body.get("path", "")
            if not os.path.exists(snap) or not snap.endswith((".jps", ".hprof")):
                return self.send_error_json(400, "Snapshot file not found: " + snap)
            jp = ENV.get("jprofiler")
            if not jp:
                return self.send_error_json(400, "JProfiler not found")
            if sys.platform == "darwin":
                subprocess.Popen(["open", "-a", "JProfiler", snap])
            else:
                subprocess.Popen([str(Path(jp) / "bin" / "jprofiler"), snap], start_new_session=True)
            return self.send_json({"ok": True})
        return self.send_error_json(404, "Endpoint not found")

    def api_get(self, path):
        if path == "/api/env":
            running = STORE.running()
            load = os.getloadavg()[0] if hasattr(os, "getloadavg") else None
            return self.send_json({
                **ENV,
                "vlxBuilt": all((REPO_ROOT / "dist" / f).exists() for f in ["vlx-cli.jar", "vlx-server.jar", "vlx-agent.jar"]),
                "guideBuilt": (GUIDE_DIR / "target" / "guide-shop.jar").exists(),
                "webBuilt": (REPO_ROOT / "vlx-web" / "dist" / "index.html").exists(),
                "running": running.to_dict() if running else None,
                "queued": STORE.queued_count(),
                "load": round(load, 2) if load is not None else None,
                "cpus": os.cpu_count(),
                "work": str(WORK),
            })
        if path == "/api/scenarios":
            return self.send_json({"scenarios": SCENARIOS, "latest": latest_by_tool(),
                                   "compareScenarios": COMPARE_SCENARIOS})
        if path == "/api/jobs":
            return self.send_json({"jobs": [j.to_dict() for j in STORE.list()]})
        m = re.fullmatch(r"/api/jobs/([\w-]+)", path)
        if m:
            job = STORE.get(m.group(1))
            return self.send_json(job.to_dict(with_lines=True)) if job else self.send_error_json(404, "Run not found")
        m = re.fullmatch(r"/api/jobs/([\w-]+)/stream", path)
        if m:
            job = STORE.get(m.group(1))
            return self.stream(job) if job else self.send_error_json(404, "Run not found")
        m = re.fullmatch(r"/api/source/([\w.]+\.java)", path)
        if m:
            allowed = {s["source"] for s in SCENARIOS if s["source"]}
            name = m.group(1)
            if name not in allowed:
                return self.send_error_json(404, "Source file not found")
            return self.send_json({"name": name, "text": (SOURCE_DIR / name).read_text(encoding="utf-8")})
        return self.send_error_json(404, "Endpoint not found")

    def create_job(self, body):
        kind = body.get("kind")
        try:
            seconds = int(body.get("seconds", 30))
        except (TypeError, ValueError):
            return self.send_error_json(400, "Duration must be an integer")
        if kind in ("vlx", "jprofiler"):
            scenario = body.get("scenario")
            if scenario not in SCENARIO_IDS:
                return self.send_error_json(400, "Unknown scenario")
            if kind == "jprofiler" and not ENV.get("jprofiler"):
                return self.send_error_json(400, "JProfiler not found; cannot run JProfiler capture")
            if not 15 <= seconds <= 1800:
                return self.send_error_json(400, "Duration must be between 15 and 1800 seconds")
            params = {"scenario": scenario, "seconds": seconds}
        elif kind == "verify":
            scenarios = [s for s in body.get("scenarios", []) if s in SCENARIO_IDS]
            if not scenarios:
                return self.send_error_json(400, "Select at least one scenario")
            if not 15 <= seconds <= 300:
                return self.send_error_json(400, "Per-scenario duration must be between 15 and 300 seconds")
            params = {"scenarios": scenarios, "seconds": seconds}
        elif kind == "compare":
            scenarios = [s for s in body.get("scenarios", []) if s in COMPARE_SCENARIOS]
            rounds = int(body.get("rounds", 3))
            if not scenarios:
                return self.send_error_json(400, "Select at least one scenario")
            if not 16 <= seconds <= 600 or not 1 <= rounds <= 10:
                return self.send_error_json(400, "Round duration must be 16 to 600 seconds and rounds 1 to 10")
            params = {"scenarios": scenarios, "seconds": seconds, "rounds": rounds}
        else:
            return self.send_error_json(400, "Unknown job kind")
        job = STORE.submit(kind, params)
        return self.send_json(job.to_dict(), 201)

    def stream(self, job):
        """Stream log lines and job status via Server-Sent Events, replaying existing lines first."""
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        sent = 0
        last_status = None
        try:
            while True:
                with job.cond:
                    if sent >= len(job.lines) and job.status == last_status and job.status not in TERMINAL:
                        job.cond.wait(timeout=15)
                    new_lines = job.lines[sent:]
                    status = job.status
                if new_lines:
                    payload = json.dumps(new_lines, ensure_ascii=False)
                    self.wfile.write(f"event: lines\ndata: {payload}\n\n".encode("utf-8"))
                    sent += len(new_lines)
                if status != last_status:
                    self.wfile.write(f"event: status\ndata: {json.dumps(job.to_dict(), ensure_ascii=False)}\n\n".encode("utf-8"))
                    last_status = status
                if not new_lines and status == last_status:
                    self.wfile.write(b": keep-alive\n\n")
                self.wfile.flush()
                if status in TERMINAL and sent >= len(job.lines):
                    self.wfile.write(b"event: end\ndata: {}\n\n")
                    self.wfile.flush()
                    return
        except (BrokenPipeError, ConnectionResetError):
            return


class Server(http.server.ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def main():
    global STORE, VIEWER, ENV
    (WORK / "console").mkdir(parents=True, exist_ok=True)
    java = find_java()
    ENV = {"java": java, "jprofiler": find_jprofiler(), "port": PORT, "viewerPort": VIEWER_PORT,
           "platform": sys.platform}
    STORE = JobStore()
    VIEWER = Viewer(java)
    httpd = Server(("127.0.0.1", PORT), Handler)

    def shutdown(*_):
        running = STORE.running()
        if running:
            STORE.cancel(running)
        VIEWER.stop()
        threading.Thread(target=httpd.shutdown, daemon=True).start()

    signal.signal(signal.SIGINT, shutdown)
    signal.signal(signal.SIGTERM, shutdown)
    print(f"Example console started: http://127.0.0.1:{PORT}", flush=True)
    print(f"JDK: {java or 'not found'}; JProfiler: {ENV['jprofiler'] or 'not found'}", flush=True)
    httpd.serve_forever()


if __name__ == "__main__":
    main()
