#!/usr/bin/env python3
"""Run two real SkyBlock clients before and after a clean standalone Paper restart."""
import argparse
from contextlib import ExitStack
import fcntl
import json
import os
from pathlib import Path
import subprocess
import tempfile

import local


def run(reports, fixture):
    environment = {key: value for key, value in os.environ.items() if not key.startswith("NEXUS_")}
    environment["NEXUS_GAME_TYPE"] = "skyblock"
    port = local.port()
    cli = local.BUILD / "install/bots/bin/bots"
    args = ["java", "-XX:ActiveProcessorCount=2", "-Xms128m", "-Xmx950m",
            f"-DbundlerRepoDir={local.BUILD / 'paper-libraries'}",
            "-jar", local.runtime("paper"), "--nogui"]
    with tempfile.TemporaryDirectory(prefix="nexus-skyblock-") as directory:
        paper = Path(directory)
        plugins = paper / "plugins"
        plugins.mkdir()
        local.plugin("platform/paper-core", plugins, fixture)
        local.plugin("games/skyblock", plugins, fixture)
        # A join or wake rescans the island before challenges and upgrades unlock. Scan at the configured
        # maximum so the fixed scenario pauses also hold on a slower runner.
        defaults = (local.ROOT / "games/skyblock/src/main/resources/config.yml").read_text()
        if "scan-chunks-per-cycle: 2\n" not in defaults:
            raise RuntimeError("games/skyblock config.yml no longer sets scan-chunks-per-cycle: 2")
        (plugins / "NexusSkyBlock").mkdir()
        (plugins / "NexusSkyBlock/config.yml").write_text(
            defaults.replace("scan-chunks-per-cycle: 2\n", "scan-chunks-per-cycle: 8\n"))
        players = ("NexusBot01", "NexusBot02")
        whitelist = [{"name": player, "uuid": local.offline_uuid(player)} for player in players]
        (paper / "whitelist.json").write_text(json.dumps(whitelist))
        (paper / "eula.txt").write_text("eula=true\n")
        (paper / "server.properties").write_text(
            f"server-ip={local.HOST}\nserver-port={port}\nonline-mode=false\nwhite-list=true\nenforce-secure-profile=false\n"
            "view-distance=4\nsimulation-distance=3\nspawn-protection=0\nallow-flight=true\n"
            "max-players=12\nlevel-seed=17\npause-when-empty-seconds=-1\n"
        )
        for scenario in ("skyblock", "skyblock-wake"):
            with ExitStack() as stack:
                paper_log = reports / f"{scenario}-paper.log"
                server = local.start(stack, args, paper, paper_log, environment, console="stop")
                local.wait_for(server, paper_log, "Done (", 180)
                script = local.MODULE / "src/main/resources/scenarios" / f"{scenario}.scenario"
                with (reports / f"{scenario}-clients.log").open("w") as log:
                    subprocess.run([cli, "scenario", scenario, "--port", str(port), "--bots", "2",
                                    "--script", script, "--report", reports / f"{scenario}.json"],
                                   check=True, stdout=log, stderr=subprocess.STDOUT, timeout=140, env=environment)
                local.stop(server, "stop")
                shutdown = paper_log.read_text(errors="replace")
                if (server.returncode != 0 or "All RegionFile I/O tasks to complete" not in shutdown
                        or "Error occurred while disabling NexusSkyBlock" in shutdown
                        or "SkyBlock shutdown ledger flush failed" in shutdown):
                    raise RuntimeError(f"Paper failed to save and stop cleanly. See {paper_log}")
            (world_ledger,) = paper.rglob("nexus-skyblock.json")
            ledger = json.loads(world_ledger.read_text())
            (reports / f"{scenario}-state.json").write_text(json.dumps(ledger, indent=2) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--built-plugins", action="store_true", help="Use staged plugin jars and bot distribution")
    args = parser.parse_args()
    if not args.built_plugins:
        subprocess.run([local.ROOT / "gradlew", "--console=plain", ":tools:bots:installDist",
                        ":platform:paper-core:shadowJar", ":games:skyblock:shadowJar"], cwd=local.ROOT, check=True)
    reports = local.BUILD / "reports/e2e/skyblock"
    reports.mkdir(parents=True, exist_ok=True)
    fixture = {"paper": "26.3-273", "prebuilt": args.built_plugins, "plugins": {}}
    with (local.BUILD / "local-e2e.lock").open("w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        try:
            run(reports, fixture)
        finally:
            (reports / "fixture.json").write_text(json.dumps(fixture, indent=2) + "\n")


if __name__ == "__main__":
    main()
