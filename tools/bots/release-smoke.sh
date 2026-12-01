#!/usr/bin/env bash
# One shared-machine fixture at a time. local.py unwinds its process stack on TERM.
set -u
cd "$(dirname "$0")/../.." || exit 1
exec python3 - "$@" <<'PY'
import os
from pathlib import Path
import subprocess
import sys
import time

scenarios = Path("tools/bots/src/main/resources/scenarios")
budget = int(os.environ.get("E2E_BUDGET_SECONDS", "3600"))
started = time.monotonic()
rows = []
for script in sorted(scenarios.glob("*.scenario")):
    name = script.stem
    begin = time.monotonic()
    remaining = budget - (begin - started)
    if remaining <= 0:
        rows.append((name, "BUDGET EXHAUSTED", 0))
        continue
    args = ["--bots", "3"] if name == "spectators" else []
    with subprocess.Popen([sys.executable, "tools/bots/local.py", name, *args, *sys.argv[1:]]) as child:
        try:
            rc = child.wait(timeout=remaining)
            status = "PASS" if rc == 0 else "SKIP" if rc == 77 else "FAIL"
        except subprocess.TimeoutExpired:
            child.terminate()
            child.wait()
            status = "TIMEOUT"
        except KeyboardInterrupt:
            child.terminate()
            child.wait()
            raise
    rows.append((name, status, round(time.monotonic() - begin, 1)))
summary = "| Scenario | Result | Seconds |\n|---|---|---:|\n" + "\n".join(
    f"| {name} | {status} | {elapsed} |" for name, status, elapsed in rows)
print(summary, flush=True)
if os.environ.get("GITHUB_STEP_SUMMARY"):
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as dest:
        print(summary, file=dest)
sys.exit(any(status not in ("PASS", "SKIP") for _, status, _ in rows))
PY
