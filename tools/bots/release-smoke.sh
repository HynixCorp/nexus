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
# Every built-in scenario once, then an eight-client FightClub roster (the shared-machine ceiling is 12).
runs = [(script.stem, script.stem, []) for script in sorted(scenarios.glob("*.scenario"))]
runs.append(("fightclub-8", "fightclub", ["--bots", "8"]))
for label, name, args in runs:
    begin = time.monotonic()
    remaining = budget - (begin - started)
    if remaining <= 0:
        rows.append((label, "BUDGET EXHAUSTED", 0))
        continue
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
    rows.append((label, status, round(time.monotonic() - begin, 1)))
summary = "| Scenario | Result | Seconds |\n|---|---|---:|\n" + "\n".join(
    f"| {name} | {status} | {elapsed} |" for name, status, elapsed in rows)
print(summary, flush=True)
reports = Path("tools/bots/build/reports/e2e")
reports.mkdir(parents=True, exist_ok=True)
(reports / "summary.md").write_text(summary + "\n")
if os.environ.get("GITHUB_STEP_SUMMARY"):
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as dest:
        print(summary, file=dest)
sys.exit(any(status not in ("PASS", "SKIP") for _, status, _ in rows))
PY
