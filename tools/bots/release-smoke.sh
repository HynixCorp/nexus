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
# Persistent and continuous modes run through their own fixture scripts, which also drive the scenario's
# companion phase (the post-restart checks); local.py only knows the match scenarios.
fixtures = {"kitpvp": "kitpvp_fixture.py", "lifesteal": "lifesteal_fixture.py",
            "prison": "prison_fixture.py", "skyblock": "skyblock_fixture.py",
            "woolbattle": "woolbattle_fixture.py"}
companions = {"lifesteal-restart", "prison-restored", "skyblock-wake"}
local = "tools/bots/local.py"
# Every built-in scenario once, then the eight-client FightClub roster and the eight-client ranked Duels
# fixture (the shared-machine ceiling is 12).
runs = []
for script in sorted(scenarios.glob("*.scenario")):
    if script.stem in companions:
        continue
    if script.stem in fixtures:
        runs.append((script.stem, ["tools/bots/" + fixtures[script.stem]]))
    else:
        runs.append((script.stem, [local, script.stem]))
runs.append(("fightclub-8", [local, "fightclub", "--bots", "8"]))
runs.append(("duels-8", ["tools/bots/duels_fixture.py"]))
for label, command in runs:
    begin = time.monotonic()
    remaining = budget - (begin - started)
    if remaining <= 0:
        rows.append((label, "BUDGET EXHAUSTED", 0))
        continue
    with subprocess.Popen([sys.executable, *command, *sys.argv[1:]]) as child:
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
