#!/usr/bin/env python3
"""Play and reboot the same standalone Prison world with protocol clients and accelerated prices."""
import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import subprocess
import tempfile

import local


def run(built_plugins):
    tasks = [":tools:bots:installDist"]
    if not built_plugins:
        tasks.extend([":games:prison:shadowJar", ":platform:paper-core:shadowJar"])
    subprocess.run([local.ROOT / "gradlew", "--console=plain", *tasks], cwd=local.ROOT, check=True)
    reports = local.BUILD / "reports/e2e/prison"
    reports.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="nexus-prison-") as temp:
        world = Path(temp)
        port = local.port()
        plugins = world / "plugins"
        plugins.mkdir()
        fixture = {"plugins": {}}
        for module in ("platform/paper-core", "games/prison"):
            local.plugin(module, plugins, fixture)
        env = {k: v for k, v in os.environ.items() if not k.startswith("NEXUS_")}
        settings = {"prison.economy.rank-base": "1", "prison.economy.ore-price": "500",
                    "prison.mine.seasonal-percent": "0", "prison.mine.width": "3", "prison.mine.depth": "1",
                    "prison.mine.depletion-percent": "10", "prison.economy.private-mine-price": "10",
                    "prison.economy.upgrade-base": "1"}
        env.update(NEXUS_GAME_TYPE="prison", NEXUS_SERVER_KIND="PERSISTENT", NEXUS_SETTINGS=json.dumps(settings))
        names = ("NexusBot01", "NexusBot02")
        (world / "whitelist.json").write_text(json.dumps([{"name": n, "uuid": local.offline_uuid(n)} for n in names]))
        (world / "server.properties").write_text(f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\nwhite-list=true\n"
            "spawn-protection=0\nview-distance=3\nsimulation-distance=3\nenforce-secure-profile=false\n"
            "allow-flight=true\nlevel-seed=17\npause-when-empty-seconds=-1\n")
        (world / "eula.txt").write_text("eula=true\n")
        for stage in ("prison", "prison-restored"):
            with ExitStack() as stack:
                log = reports / f"{stage}.log"
                java = ["java", "-XX:ActiveProcessorCount=2", "-Xms128m", "-Xmx950m",
                        f"-DbundlerRepoDir={local.BUILD / 'paper-libraries'}", "-jar", local.runtime("paper"), "--nogui"]
                proc = local.start(stack, java, world, log, env, console="stop")
                local.wait_for(proc, log, "Done (", 180)
                cli = local.BUILD / "install/bots/bin/bots"
                subprocess.run([cli, "scenario", stage, "--bots", "2", "--port", str(port), "--report",
                                reports / f"{stage}.json"], env=env, check=True, timeout=240)
                local.stop(proc, "stop")
                if proc.returncode != 0:
                    raise RuntimeError(f"Paper exited {proc.returncode} during {stage}")
                local.verify_plugin_lifecycle(log)
        (reports / "fixture.json").write_text(json.dumps(fixture, indent=2) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--built-plugins", action="store_true")
    run(parser.parse_args().built_plugins)
