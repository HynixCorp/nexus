#!/usr/bin/env python3
"""Run the FightClub bot fixture with the standalone cosmetics plugin and its own scenario."""
import fcntl
import importlib.util
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
HARNESS = ROOT / "tools/bots"
sys.path.insert(0, str(HARNESS))
SPEC = importlib.util.spec_from_file_location("nexus_local", HARNESS / "local.py")
FIXTURE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(FIXTURE)


def main():
    reports = FIXTURE.BUILD / "reports/e2e/cosmetics-fightclub"
    reports.mkdir(parents=True, exist_ok=True)
    original_plugin = FIXTURE.plugin
    original_start = FIXTURE.start

    def stage(module, dest, fixture):
        original_plugin(module, dest, fixture)
        if module == "games/fightclub":
            original_plugin("features/cosmetics", dest, fixture)

    def start(stack, cmd, cwd, log, env, console=None):
        if Path(cmd[0]).name == "bots":
            cmd = [*cmd, "--script", HERE / "fightclub.scenario"]
        return original_start(stack, cmd, cwd, log, env, console)

    FIXTURE.plugin = stage
    FIXTURE.start = start
    FIXTURE.SETTINGS["fightclub"]["countdown-seconds"] = 20
    evidence = {"paper": "26.3-273", "prebuilt": True, "plugins": {}, "teleport": False}
    with (FIXTURE.BUILD / "local-e2e.lock").open("w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        try:
            FIXTURE.run("fightclub", 2, reports, True, evidence)
        finally:
            (reports / "fixture.json").write_text(json.dumps(evidence, indent=2) + "\n")


if __name__ == "__main__":
    main()
