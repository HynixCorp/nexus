#!/usr/bin/env python3
"""Run a hosted four-team match with real clients and a short life limit."""
import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile
import time

import local


def stage(log, console, handled):
    for request in re.findall(r"^E2E fixture woolbattle-duel ([234])-([12])$", log, re.M):
        if request in handled:
            continue
        handled.add(request)
        number, life = request
        # Both players stand on the center island until the stick sends the victim over its diagonal edge.
        target = f"NexusBot0{number}"
        console.write(f"execute at NexusBot01 run tp {target} 3.75 81 3.75\n"
                      "execute at NexusBot01 run tp NexusBot01 2.15 81 2.15 -45 0\n"
                      f"say woolbattle-duel {number}-{life} ready\n")
        console.flush()


def run(built_plugins):
    tasks = [":tools:bots:installDist"]
    modules = ("platform/paper-core", "games/woolbattle", "features/cosmetics", "features/guard")
    if not built_plugins:
        tasks.extend(f":{module.replace('/', ':')}:shadowJar" for module in modules)
    subprocess.run([local.ROOT / "gradlew", "--console=plain", "--max-workers=2", *tasks], cwd=local.ROOT, check=True)
    reports = local.BUILD / "reports/e2e/woolbattle"
    reports.mkdir(parents=True, exist_ok=True)
    report = reports / "report.json"
    report.unlink(missing_ok=True)
    paper_log, client_log = reports / "paper.log", reports / "client.log"
    fixture = {"prebuilt": built_plugins, "plugins": {}}
    players = [f"NexusBot{i:02}" for i in range(1, 5)]
    whitelist = [{"name": name, "uuid": local.offline_uuid(name)} for name in players]
    settings = {"woolbattle.lives": "2", "game.countdown-seconds": "2", "game.recycle-seconds": "4",
                "woolbattle.spawn-protection-seconds": "0"}
    env = {key: value for key, value in os.environ.items() if not key.startswith("NEXUS_")}
    env.update(NEXUS_GAME_TYPE="woolbattle", NEXUS_SERVER_KIND="CUSTOM_GAME", NEXUS_OWNER_UUID=whitelist[0]["uuid"],
               NEXUS_SETTINGS=json.dumps(settings))
    with tempfile.TemporaryDirectory(prefix="nexus-e2e-woolbattle-") as temp, ExitStack() as stack:
        work = Path(temp)
        plugins = work / "plugins"
        plugins.mkdir()
        for module in modules:
            local.plugin(module, plugins, fixture)
        port = local.port()
        (work / "eula.txt").write_text("eula=true\n")
        (work / "whitelist.json").write_text(json.dumps(whitelist))
        (work / "server.properties").write_text(f"server-ip={local.HOST}\nserver-port={port}\nonline-mode=false\n"
            "white-list=true\nenforce-secure-profile=false\nview-distance=4\nsimulation-distance=3\nspawn-protection=0\n"
            "allow-flight=true\nmax-players=16\nlevel-seed=17\npause-when-empty-seconds=-1\n")
        paper = local.start(stack, ["java", "-XX:ActiveProcessorCount=2", "-Xms128m", "-Xmx950m",
            f"-DbundlerRepoDir={local.BUILD / 'paper-libraries'}", "-jar", local.runtime("paper"), "--nogui"],
            work, paper_log, env, console="stop")
        local.wait_for(paper, paper_log, "Done (", 180)
        cli = local.BUILD / "install/bots/bin/bots"
        clients = local.start(stack, [cli, "scenario", "woolbattle", "--port", str(port), "--bots", "4", "--report", report],
                              work, client_log, env)
        deadline = time.monotonic() + 150
        handled = set()
        while clients.poll() is None:
            if time.monotonic() >= deadline:
                raise RuntimeError(f"Wool Battle client deadline expired; see {reports}")
            stage(client_log.read_text(), paper.stdin, handled)
            time.sleep(.1)
        print(client_log.read_text(), flush=True)
        if clients.returncode:
            raise RuntimeError(f"Wool Battle client scenario failed; see {reports}")
        if paper.wait(timeout=30) != 0:
            raise RuntimeError("Paper exited abnormally after the match")
        local.verify_plugin_lifecycle(paper_log)
        expected = "Standalone match result for woolbattle (4 players)"
        if expected not in paper_log.read_text(errors="replace"):
            raise RuntimeError(f"Missing result confirmation in {paper_log}: {expected}")
        result = json.loads(report.read_text())
        result["fixture"] = fixture
        result["tests"].append({"action": "standalone result and process exit", "status": "PASS",
                                "millis": 0, "evidence": expected})
        report.write_text(json.dumps(result, indent=2) + "\n")
        print(f"PASS {expected} · Paper exited with status 0")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--built-plugins", action="store_true")
    args = parser.parse_args()
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    run(args.built_plugins)
