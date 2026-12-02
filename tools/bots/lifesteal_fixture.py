"""Run the two-client Lifesteal fight and restart on one temporary Paper world."""
from contextlib import ExitStack
import json
import os
from pathlib import Path
import tempfile
import time
from zipfile import ZipFile

import local

SCENARIOS = local.MODULE / "src/main/resources/scenarios"
COMMANDS = {
    "arena": [
        "fill 0 99 0 8 99 8 stone", "fill 0 100 0 8 104 8 air",
        "tp NexusBot01 3 100 3", "tp NexusBot02 4.5 100 3",
        "effect give NexusBot01 minecraft:resistance 120 4 true",
        "item replace entity NexusBot01 weapon.mainhand with diamond_sword",
        "say Lifesteal arena ready",
    ],
    "body-stage": ["tp NexusBot01 3 100 3", "tp NexusBot02 4.5 100 3", "say Body test ready"],
    "combat-quit": ["damage NexusBot02 0.5 minecraft:player_attack by NexusBot01", "kick NexusBot02 Testing combat body"],
    "body-kill": ["damage @e[type=minecraft:mannequin,limit=1] 30 minecraft:player_attack by NexusBot01"],
    "final-totem": [
        'item replace entity NexusBot01 weapon.mainhand with echo_shard[minecraft:custom_data={PublicBukkitValues:{"nexuslifesteal:item":"revive"}}]',
        "say Final totem ready",
    ],
    "totem": [
        'item replace entity NexusBot01 weapon.mainhand with echo_shard[minecraft:custom_data={PublicBukkitValues:{"nexuslifesteal:item":"revive"}}]',
        "say Revival Totem ready",
    ],
}


def run():
    reports = local.BUILD / "reports/e2e/lifesteal"
    reports.mkdir(parents=True, exist_ok=True)
    fixture = {"prebuilt": True, "plugins": {}}
    env = {k: v for k, v in os.environ.items() if not k.startswith("NEXUS_")}
    with tempfile.TemporaryDirectory(prefix="lifesteal-") as temp:
        paper = Path(temp)
        folder = paper / "plugins/NexusLifesteal"
        folder.mkdir(parents=True)
        for module in ("platform/paper-core", "games/lifesteal"):
            local.plugin(module, folder.parent, fixture)
        with ZipFile(next(folder.parent.glob("nexus-lifesteal*.jar"))) as jar:
            config = jar.read("config.yml").decode()
        for key, original, override in (("initial", "10", "1"), ("revived", "3", "1"),
                ("newbie-seconds", "1800", "0"), ("spawn-radius", "32", "0"), ("same-address", "true", "false")):
            config = config.replace(f"  {key}: {original}", f"  {key}: {override}")
        (folder / "config.yml").write_text(config)
        (paper / "whitelist.json").write_text(json.dumps([
            {"name": name, "uuid": local.offline_uuid(name)} for name in ("NexusBot01", "NexusBot02")]))
        port = local.port()
        (paper / "eula.txt").write_text("eula=true\n")
        (paper / "server.properties").write_text(
            f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\nenforce-secure-profile=false\n"
            "spawn-protection=0\nview-distance=4\nsimulation-distance=3\nlevel-seed=17\nallow-flight=true\n")
        for name in ("lifesteal", "lifesteal-restart"):
            with ExitStack() as stack:
                log = reports / (name + "-paper.log")
                server = local.start(stack, ["java", "-XX:ActiveProcessorCount=2", "-Xmx1G",
                    f"-DbundlerRepoDir={local.BUILD / 'paper-libraries'}", "-jar", local.runtime("paper"),
                    "--nogui"], paper, log, env, console="stop")
                local.wait_for(server, log, "Done (", 180)
                botlog = reports / (name + "-clients.log")
                clients = local.start(stack, [local.BUILD / "install/bots/bin/bots", "scenario", name,
                    "--port", str(port), "--script", SCENARIOS / (name + ".scenario"),
                    "--report", reports / (name + ".json")], paper, botlog, env)
                handled = set()
                deadline = time.monotonic() + 150
                while clients.poll() is None and time.monotonic() < deadline:
                    output = botlog.read_text()
                    for step, commands in COMMANDS.items():
                        if step not in handled and "E2E fixture " + step in output:
                            server.stdin.write("\n".join(commands) + "\n")
                            server.stdin.flush()
                            handled.add(step)
                    time.sleep(.15)
                if clients.poll() != 0:
                    raise RuntimeError(botlog.read_text()[-4000:])
                local.stop(server, "stop")
                if server.wait() != 0:
                    raise RuntimeError(log.read_text()[-4000:])
                local.verify_plugin_lifecycle(log)
                ledger = json.loads((folder / "season.json").read_text())
                if ledger["version"] != 2 or set(ledger["chambers"]) != {"10,0", "-10,0", "0,10", "0,-10"}:
                    raise RuntimeError("Missing season ledger or trial chamber placement receipts")
        (reports / "fixture.json").write_text(json.dumps(fixture, indent=2))
        print("PASS Lifesteal fight, elimination, revival and Paper restart")


if __name__ == "__main__":
    run()
