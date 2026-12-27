"""Format JSON responses from vlx-server into concise terminal summaries. Invoked by run-vlx.zsh."""
import json
import sys


def deadlock(data):
    cycles = data.get("deadlocks") or []
    if not data.get("deadlockDetectable", False):
        print("This snapshot did not record monitor owners; deadlock detection is unavailable.")
        return
    if not cycles:
        print("No deadlocks detected.")
        return
    for c in cycles:
        print(f"Deadlock #{c['id']}, detected at {c['detectedAtNanos'] / 1e9:.2f}s after capture start:")
        for link in c["links"]:
            print(f"  Thread {link['threadName']} waiting for monitor {link['monitor']}, "
                  f"held by {link['waitsForThreadName']} "
                  f"(blocked {link['durationNanos'] / 1e9:.1f}s at {link['stackTop']})")


def exceptions(data):
    if not data.get("enabled", False):
        print("This snapshot did not record exceptions. Add exceptions=true when profiling.")
        return
    print(f"Total thrown: {data['totalCount']:,} across {data['siteCount']} throw sites "
          f"({data['dropped']:,} dropped due to per-second rate limit)")
    print(f"{'Count':>12}  Exception Class / Throw Site")
    for s in data["sites"][:8]:
        print(f"{s['count']:>12,}  {s['exceptionClass']}  <-  {s['throwSite']}")


MODES = {"deadlock": deadlock, "exceptions": exceptions}

if __name__ == "__main__":
    MODES[sys.argv[1]](json.load(sys.stdin))
