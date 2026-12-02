"""Run the existing game fixtures with the built guard JAR and a bounded measurement trace."""
import json
import os
from pathlib import Path
import subprocess
import sys
from unittest.mock import patch

root = Path(__file__).resolve().parents[5]
sys.path.insert(0, str(root / "tools/bots"))
import local
import duels_fixture

scenario = sys.argv[1]
report = local.BUILD / "reports/guard" / scenario
report.mkdir(parents=True, exist_ok=True)
fixture = {"plugins": {}, "teleport": False}
install = local.plugin
run = subprocess.run


def stage(module, dest, metadata):
    install(module, dest, metadata)
    if module == "platform/paper-core":
        install("features/guard", dest, metadata)


def prebuilt(cmd, *args, **kwargs):
    if cmd == [root / "gradlew", "--console=plain", ":tools:bots:installDist"]:
        if not (local.BUILD / "install/bots/bin/bots").is_file():
            raise FileNotFoundError("Stage the bot distribution before running guard fixtures")
        return subprocess.CompletedProcess(cmd, 0)
    return run(cmd, *args, **kwargs)


os.environ["JAVA_TOOL_OPTIONS"] = os.environ.get("JAVA_TOOL_OPTIONS", "") + " -Dnexus.guard.trace=true"
with patch.object(local, "plugin", stage), patch.object(duels_fixture, "plugin", stage), patch.object(subprocess, "run", prebuilt):
    if scenario == "duels-8":
        fixture = duels_fixture.run(report, True)
    elif scenario in ("fightclub", "bedwars"):
        local.run(scenario, local.MIN_BOTS.get(scenario, 2), report, True, fixture)
    else:
        raise ValueError(scenario)
text = (report / "paper.log").read_text()
assert "Enabling NexusGuard" in text and "[NexusGuard] TRACE " in text, "guard did not sample gameplay"
assert "Guard alert " not in text and "Guard violation " not in text, "guard flagged ordinary gameplay"
(report / "guard.json").write_text(json.dumps({"violations": 0, "fixture": fixture}, indent=2))
print("PASS", scenario, "zero guard violations")
