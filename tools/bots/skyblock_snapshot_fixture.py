#!/usr/bin/env python3
"""Restore a SkyBlock auction from a periodic snapshot taken with both clients online."""
import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

import local

SCENARIOS = local.MODULE / "src/main/resources/scenarios"
BUCKET = "snapshots"
PREFIX = "servers/skyblock-fixture"
PLAYERS = ("NexusBot01", "NexusBot02")


def run(agent, s3rver):
    reports = local.BUILD / "reports/e2e/skyblock-snapshot"
    reports.mkdir(parents=True, exist_ok=True)
    env = {key: value for key, value in os.environ.items()
           if not key.startswith(("NEXUS_", "AWS_", "KUBERNETES_", "POD_"))}
    java = ["java", "-XX:ActiveProcessorCount=2", "-Xms128m", "-Xmx950m",
            f"-DbundlerRepoDir={local.BUILD / 'paper-libraries'}", "-jar", local.runtime("paper"), "--nogui"]
    cli = local.BUILD / "install/bots/bin/bots"
    with tempfile.TemporaryDirectory(prefix="nexus-skyblock-snapshot-") as temp, ExitStack() as stack:
        work = Path(temp)
        storage = work / "objects"
        storage.mkdir()
        s3_port = local.port()
        object_log = reports / "s3rver.log"
        server = local.start(stack, [s3rver, "-d", storage, "-a", local.HOST, "-p", str(s3_port),
                                    "--configure-bucket", BUCKET], work, object_log, env)
        local.wait_for(server, object_log, "listening on", 15)

        live = work / "live"
        live.mkdir()
        game_port = local.port()
        (live / "server.properties").write_text("view-distance=4\nsimulation-distance=3\nspawn-protection=0\n"
            "allow-flight=true\nlevel-seed=17\npause-when-empty-seconds=-1\nwhite-list=true\n")
        (live / "whitelist.json").write_text(json.dumps([
            {"name": player, "uuid": local.offline_uuid(player)} for player in PLAYERS]))
        packaged = work / "plugins"
        packaged.mkdir()
        fixture = {"prebuilt": True, "plugins": {}}
        for module in ("platform/paper-core", "games/skyblock"):
            local.plugin(module, packaged, fixture)
        for name in ("core", "skyblock"):
            (next(packaged.glob(f"nexus-{name}-*-all.jar"))).rename(packaged / f"nexus-{name}.jar")

        env.update(NEXUS_SERVER_ID="skyblock-fixture", NEXUS_SERVER_KIND="Persistent", NEXUS_GAME_TYPE="skyblock",
                   NEXUS_DATA_DIR=str(live), NEXUS_PLUGIN_DIR=str(packaged),
                   NEXUS_PLUGINS="nexus-core.jar,nexus-skyblock.jar", NEXUS_VELOCITY_SECRET="fixture-forwarding-key",
                   NEXUS_PERSISTENCE_MODE="Snapshot", NEXUS_BACKUP_INTERVAL_SECONDS="5", NEXUS_RETAIN_SNAPSHOTS="5",
                   NEXUS_S3_BUCKET=BUCKET, NEXUS_SNAPSHOT_PREFIX=PREFIX, NEXUS_S3_ENDPOINT=f"http://{local.HOST}:{s3_port}",
                   AWS_ACCESS_KEY_ID="S3RVER", AWS_SECRET_ACCESS_KEY="S3RVER", FIXTURE_PAPER_PORT=str(game_port))
        log = reports / "live.log"
        backend = local.start(stack, [agent, "run", "--", sys.executable, Path(__file__).resolve(), "--loopback-paper",
                                     *java], work, log, env)
        local.wait_for(backend, log, "Done (", 180)
        scenario = work / "live.scenario"
        source = (SCENARIOS / "skyblock.scenario").read_text()
        # Let the island rescan after the invited player loads its chunks.
        scenario.write_text(source.replace("command is challenges foundations", "pause 4\ncommand is challenges foundations")
                            + "\npause 25\n")
        clients = local.start(stack, [cli, "scenario", "skyblock", "--bots", "2", "--port", str(game_port),
                                      "--script", scenario, "--report", reports / "live.json"],
                              work, reports / "live-clients.log", env)
        restore_env = dict(env, NEXUS_DATA_DIR=str(work / "restored"))
        manifest = restore_purchase(agent, restore_env, backend, clients, log, work, reports)
        if clients.wait(timeout=40) != 0:
            raise RuntimeError("Live SkyBlock bot scenario failed")
        backend.terminate()
        if backend.wait(timeout=45) != 0:
            raise RuntimeError("Original SkyBlock backend failed to stop")

        restored = work / "restored"
        plugins = restored / "plugins"
        plugins.mkdir(exist_ok=True)
        for jar in packaged.glob("*.jar"):
            shutil.copy(jar, plugins)
        standalone = {key: value for key, value in env.items() if not key.startswith(("NEXUS_", "AWS_"))}
        wake = local.start(stack, [sys.executable, Path(__file__).resolve(), "--loopback-paper", *java],
                           restored, reports / "restored.log", standalone, console="stop")
        local.wait_for(wake, reports / "restored.log", "Done (", 180)
        subprocess.run([cli, "scenario", "skyblock-wake", "--bots", "2", "--port", str(game_port),
                        "--script", SCENARIOS / "skyblock-wake.scenario", "--report", reports / "restored.json"],
                       env=standalone, timeout=120, check=True)
        local.stop(wake, "stop")
        if wake.returncode != 0:
            raise RuntimeError("Restored SkyBlock backend failed to stop")
        (reports / "fixture.json").write_text(json.dumps({**fixture, "onlineSnapshot": manifest}, indent=2) + "\n")


def restore_purchase(agent, env, backend, clients, log, work, reports):
    seen = set()
    live_players = [local.offline_uuid(name) for name in PLAYERS]
    restored = Path(env["NEXUS_DATA_DIR"])
    deadline = time.monotonic() + 110
    local.wait_for(clients, reports / "live-clients.log", "chat Auction purchase saved", 100)
    while time.monotonic() < deadline and backend.poll() is None and clients.poll() is None:
        for line in log.read_text(errors="replace").splitlines():
            if not line.startswith("{"):
                continue
            entry = json.loads(line)
            if entry.get("msg") != "snapshot committed" or entry.get("operation") != "backup":
                continue
            key = entry["key"]
            if key in seen:
                continue
            seen.add(key)
            if restored.exists():
                shutil.rmtree(restored)
            with (reports / "restore.log").open("a") as output:
                subprocess.run([agent, "restore", "--key", key], cwd=work, env=env, check=True, timeout=30,
                               stdout=output, stderr=subprocess.STDOUT)
            ledgers = list(restored.rglob("nexus-skyblock.json"))
            if len(ledgers) != 1:
                continue
            ledger = json.loads(ledgers[0].read_text())
            if [ledger.get("wallets", {}).get(player) for player in live_players] != [9, 31] or ledger["listings"]:
                continue
            if (clients.poll() is not None or backend.poll() is not None
                    or any(f"{player} left the game" in log.read_text(errors="replace") for player in PLAYERS)):
                raise RuntimeError("The purchase archive was selected after the session ended")
            if any(not list(restored.rglob(f"{player}.dat")) for player in live_players):
                raise RuntimeError("The selected archive is missing Paper player data")
            if not (restored / "plugins/NexusSkyBlock/session-results.bin").is_file():
                raise RuntimeError("The selected archive is missing the session journal")
            (reports / "archived-ledger.json").write_text(json.dumps(ledger, indent=2) + "\n")
            print(f"Selected online purchase archive {key}", flush=True)
            return {"key": key, "balances": [9, 31], "clientsOnline": True}
        time.sleep(.25)
    raise RuntimeError(f"No periodic snapshot included the purchase with both clients connected. See {log}")


def loopback_paper(args):
    # The production agent prepares Velocity forwarding. This local fixture admits offline protocol
    # clients directly while retaining agent identity, heartbeat, snapshot and restore behavior.
    config = Path("config/paper-global.yml")
    config.write_text("proxies:\n  velocity:\n    enabled: false\n")
    path = Path("server.properties")
    properties = dict(line.split("=", 1) for line in path.read_text().splitlines()
                      if "=" in line and not line.startswith("#"))
    properties.update({"server-ip": local.HOST, "server-port": os.environ["FIXTURE_PAPER_PORT"],
                       "online-mode": "false", "enforce-secure-profile": "false"})
    path.write_text("".join(f"{key}={value}\n" for key, value in properties.items()))
    os.execvp(args[0], args)


if __name__ == "__main__":
    if sys.argv[1:2] == ["--loopback-paper"]:
        loopback_paper(sys.argv[2:])
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--agent", type=Path, required=True, help="Path to the prebuilt Nexus agent")
    parser.add_argument("--s3rver", type=Path, required=True, help="Path to the local S3rver executable")
    args = parser.parse_args()
    run(args.agent.resolve(), args.s3rver.resolve())
