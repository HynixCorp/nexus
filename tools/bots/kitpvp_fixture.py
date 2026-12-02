#!/usr/bin/env python3
"""Exercise three real KitPvP clients and read their admitted session stats."""
import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import struct
import subprocess
import tempfile
import time
from uuid import NAMESPACE_URL, uuid5
from zipfile import ZipFile

from duels_fixture import FLAT, JVM, call, require_free_ports
from local import BUILD, HOST, ROOT, ControlPlane, offline_uuid, plugin, port, runtime, start, verify_plugin_lifecycle, wait_for

SERVER = "e2e-kitpvp"
FLEET = "kitpvp-ffa"
SCENARIO = ROOT / "tools/bots/src/main/resources/scenarios/kitpvp.scenario"
MODULES = ("platform/paper-core", "games/kitpvp", "proxy/velocity")
FIRST = "NexusBot01"
SECOND = "NexusBot02"
THIRD = "NexusBot03"
EXPECTED = {
    FIRST: {"kills": 2, "kit_classic_kills": 2, "streak_milestones": 1, "games_played": 1},
    SECOND: {"deaths": 1, "games_played": 1},
    THIRD: {"deaths": 1, "games_played": 1},
}


def catalog(work):
    file = work / "kitpvp.yaml"
    file.write_text(f"""apiVersion: nexus.jcedeno.us/v1alpha1
kind: ServerTemplate
metadata:
  name: kitpvp
  annotations: {{nexus.jcedeno.us/session-results: enabled}}
spec:
  displayName: KitPvP
  kind: Minigame
  gameType: kitpvp
  maxPlayers: 60
  defaultSettings: {{game.mode: ffa}}
---
apiVersion: nexus.jcedeno.us/v1alpha1
kind: ServerFleet
metadata: {{name: {FLEET}}}
spec: {{templateRef: kitpvp, minReplicas: 1, maxReplicas: 4, buffer: 1, softCapacity: 50, settings: {{game.mode: ffa}}}}
---
apiVersion: nexus.jcedeno.us/v1alpha1
kind: MinecraftServer
metadata: {{name: {SERVER}}}
spec: {{serverID: {SERVER}, kind: Minigame, gameType: kitpvp, templateRef: kitpvp, fleet: {FLEET}, displayName: E2E KitPvP}}
status: {{phase: Ready, podIP: {HOST}, port: 25565}}
""")
    return file


def rcon(port_number, password, commands):
    """Send console-only fixture actions to the temporary local Paper instance."""
    with socket.create_connection((HOST, port_number), timeout=5) as wire, wire.makefile("rb") as incoming:
        def packet(request, operation, text):
            body = struct.pack("<ii", request, operation) + text.encode() + b"\0\0"
            wire.sendall(struct.pack("<i", len(body)) + body)
            (size,) = struct.unpack("<i", incoming.read(4))
            reply = incoming.read(size)
            (received, _operation) = struct.unpack_from("<ii", reply)
            if received != request:
                raise RuntimeError("Paper RCON rejected the fixture request")
            return reply[8:-2].decode()

        packet(1, 3, password)
        for index, command in enumerate(commands, start=2):
            response = packet(index, 2, command)
            if response.startswith(("Unknown", "Incorrect", "No entity", "Invalid")):
                raise RuntimeError(f"Paper rejected fixture command {command!r}: {response}")


def stage_action(action, remote):
    if action == "reward":
        remote([f"execute if items entity {FIRST} hotbar.* minecraft:wind_charge run say KitPvP wind charge awarded"])
        return
    target = THIRD if action == "second" else SECOND
    prefix = "execute in minecraft:kitpvp_arena run tp"
    commands = [f"{prefix} {FIRST} -4.5 65 12.5", f"{prefix} {target} -3.1 65 12.5"]
    if action != "tag":
        commands.append(f"effect give {FIRST} minecraft:strength 90 5 true")
    else:
        commands.append(f"effect clear {FIRST} minecraft:strength")
    remote(commands)
    # Leave time for the protected landing and for velocity's chunk packets.
    time.sleep(1.4)
    if action == "tag":
        remote([f"damage {SECOND} 1 minecraft:player_attack by {FIRST}"])
    remote([f"say KitPvP {action} ready"])


def stream_stats(control, token):
    result = {}
    for player in (FIRST, SECOND, THIRD):
        stats = call(control, token, "PlayerService", "GetStats", {"uuid": offline_uuid(player), "gameType": "kitpvp"})
        result[player] = {row["key"]: int(row["value"]) for row in stats.get("stats", {}).get("stats", [])}
    return result


def reward_receipt(control, token):
    leaderboard = call(control, token, "ProgressionService", "GetProgressionLeaderboard", {
        "gameType": "kitpvp", "statKey": "kills", "limit": 10,
        "metric": "PROGRESSION_METRIC_STAT", "period": "PROGRESSION_PERIOD_ALL_TIME",
    })
    entries = leaderboard.get("entries", [])
    wallet = call(control, token, "EconomyService", "GetWallet", {"playerUuid": offline_uuid(FIRST)})["wallet"]
    coins = int(wallet.get("coins", 0))
    if not entries or entries[0]["player"]["name"] != FIRST or int(entries[0]["value"]) != 2 or coins != 5:
        return None
    return {"killsRank": int(entries[0]["rank"]), "coins": coins}


def run(reports, prebuilt):
    require_free_ports()
    tasks = [":tools:bots:installDist"]
    if not prebuilt:
        tasks += [":" + module.replace("/", ":") + ":shadowJar" for module in MODULES]
    subprocess.run([ROOT / "gradlew", "--console=plain", "--max-workers=2", *tasks], cwd=ROOT, check=True)
    env = {key: value for key, value in os.environ.items() if not key.startswith(("NEXUS_", "KUBERNETES_"))}
    env["NEXUS_GAME_SERVER_READS"] = "true"
    repo = f"-DbundlerRepoDir={BUILD / 'paper-libraries'}"
    evidence = {"plugins": {}, "prebuilt": prebuilt}
    with tempfile.TemporaryDirectory(prefix="nexus-e2e-kitpvp-") as temp, ExitStack() as stack:
        work = Path(temp)
        paper, velocity = runtime("paper"), runtime("velocity")
        broker_port = port()
        nats = f"nats://{HOST}:{broker_port}"
        broker_log = reports / "nats.log"
        broker = start(stack, [shutil.which("nats-server") or BUILD / "bin/nats-server",
                               "-a", HOST, "-p", str(broker_port), "-js", "-sd", str(work / "nats")], work, broker_log, env)
        wait_for(broker, broker_log, "Server is ready", 15)
        control = ControlPlane(stack, work, reports, env, nats, evidence, catalog(work))
        proxy_token = control.token("proxy", "proxy:kitpvp-fixture")
        queues = call(control, proxy_token, "MatchmakingService", "GetQueues", {})
        if not any(q["gameType"] == "kitpvp" and q["mode"] == "ffa" for q in queues.get("queues", [])):
            raise RuntimeError("The official KitPvP FFA queue was not registered")
        uid = uuid5(NAMESPACE_URL, f"nexus-static-catalog:MinecraftServer/nexus/{SERVER}")
        token_file = work / "paper.token"
        token_file.touch(mode=0o600)
        token_file.write_text(control.token("server", f"server:{SERVER}", f"--server-uid={uid}", "--generation=1"))
        secret = secrets.token_hex(24)

        stage = work / "stage"
        (stage / "config").mkdir(parents=True)
        (stage / "eula.txt").write_text("eula=true\n")
        (stage / "config/paper-global.yml").write_text(
            f"proxies:\n  velocity:\n    enabled: true\n    online-mode: false\n    secret: {secret}\n")
        stage_port = port()
        (stage / "server.properties").write_text(f"server-ip={HOST}\nserver-port={stage_port}\nonline-mode=false\n"
            "white-list=false\nenforce-secure-profile=false\nview-distance=3\nsimulation-distance=3\n"
            "pause-when-empty-seconds=-1\n" + FLAT)
        stage_log = reports / "staging.log"
        lobby = start(stack, [*JVM, "-Xmx600m", repo, "-jar", paper, "--nogui"], stage, stage_log, env, console="stop")

        packaged = work / "packaged"
        packaged.mkdir()
        game = work / "game"
        config = game / "plugins/NexusKitPvP"
        config.mkdir(parents=True)
        settings = ROOT / "games/kitpvp/src/main/resources/config.yml"
        source = settings.read_text().replace("    '3':\n      - {material: golden_apple, amount: 1}",
                                              "    '2':\n      - {material: wind_charge, amount: 2}")
        # Two distinct opponents suffice for the first reward and the Classic appearance in this fixture.
        source = source.replace("appearance-unlock-kills: 25", "appearance-unlock-kills: 2", 1)
        (config / "config.yml").write_text(re.sub(r"(?ms)^  events:\n.*?(?=^  arena:)", "  events: {}\n", source))
        password = secrets.token_hex(24)
        rcon_port = port()
        (game / "server.properties").write_text(f"pause-when-empty-seconds=-1\nenable-rcon=true\n"
            f"rcon.port={rcon_port}\nrcon.password={password}\nallow-flight=true\n" + FLAT)
        for module in MODULES[:2]:
            plugin(module, packaged, evidence)
        paper_env = dict(env, NEXUS_NATS_URL=nats, NEXUS_CONTROLPLANE_URL=control.url,
            NEXUS_TOKEN_FILE=str(token_file), NEXUS_SERVER_ID=SERVER, NEXUS_SERVER_KIND="MINIGAME", NEXUS_GAME_TYPE="kitpvp",
            NEXUS_TEMPLATE="kitpvp", NEXUS_FLEET=FLEET, NEXUS_MAX_PLAYERS="12", NEXUS_DATA_DIR=str(game),
            NEXUS_PLUGIN_DIR=str(packaged), NEXUS_VELOCITY_SECRET=secret, NEXUS_POD_IP=HOST,
            NEXUS_SETTINGS=json.dumps({"game.mode": "ffa", "kitpvp.spawn-protection-seconds": "1"}),
            NEXUS_PLUGINS=",".join(jar.name for jar in sorted(packaged.glob("*.jar"))))
        paper_log = reports / "paper.log"
        agent = start(stack, [BUILD / "bin/agent", "run", "--", *JVM, "-Xmx950m", repo, "-jar", paper, "--nogui"],
                      game, paper_log, paper_env)
        wait_for(lobby, stage_log, "Done (", 180)
        wait_for(agent, paper_log, "Done (", 180)

        proxy = work / "proxy"
        (proxy / "plugins").mkdir(parents=True)
        plugin("proxy/velocity", proxy / "plugins", evidence)
        proxy_port = port()
        with ZipFile(velocity) as archive:
            config = archive.read("default-velocity.toml").decode()
        config = config.replace("0.0.0.0:25565", f"{HOST}:{proxy_port}").replace("127.0.0.1:30066", f"{HOST}:{stage_port}")
        config = config.replace("online-mode = true", "online-mode = false").replace(
            "force-key-authentication = true", "force-key-authentication = false").replace(
            'player-info-forwarding-mode = "NONE"', 'player-info-forwarding-mode = "modern"')
        (proxy / "velocity.toml").write_text(re.sub(r"(?m)^login-ratelimit = .*", "login-ratelimit = 0", config))
        (proxy / "forwarding.secret").write_text(secret)
        proxy_env = dict(env, NEXUS_NATS_URL=nats, NEXUS_CONTROLPLANE_URL=control.url,
                         NEXUS_TOKEN=proxy_token, NEXUS_METRICS_PORT="0", NEXUS_PROXY_ID="kitpvp-fixture")
        proxy_log = reports / "velocity.log"
        edge = start(stack, [*JVM, "-Xmx280m", "-jar", velocity], proxy, proxy_log, proxy_env, console="shutdown")
        wait_for(edge, proxy_log, "Done (", 75)

        client_log = reports / "client.log"
        clients = start(stack, [BUILD / "install/bots/bin/bots", "scenario", "kitpvp", "--bots", "3",
            "--port", str(proxy_port), "--script", SCENARIO, "--report", reports / "client.json"], work, client_log, env)
        handled = set()
        results = {}
        rewards = None
        deadline = time.monotonic() + 250

        def remote(commands):
            rcon(rcon_port, password, commands)

        while clients.poll() is None:
            if time.monotonic() > deadline:
                raise RuntimeError("KitPvP fixture deadline expired")
            for action in re.findall(r"(?m)^E2E fixture ([a-z]+)$", client_log.read_text()):
                if action in handled:
                    continue
                if action == "first" and not 17 <= int(time.time()) % 60 <= 25:
                    continue
                if action == "persisted":
                    results = stream_stats(control, proxy_token)
                    if results != EXPECTED:
                        continue
                    rewards = reward_receipt(control, proxy_token)
                    if rewards is None:
                        continue
                    remote(["say KitPvP session stats verified"])
                else:
                    stage_action(action, remote)
                handled.add(action)
            time.sleep(.25)
        print(client_log.read_text(), flush=True)
        if clients.returncode:
            raise RuntimeError(f"KitPvP clients failed; admitted stats so far: {results}")
        control.verify_log()
    verify_plugin_lifecycle(paper_log)
    return {"status": "PASS", "stats": results, "rewards": rewards, "fixture": evidence}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--built-plugins", action="store_true")
    args = parser.parse_args()
    output = BUILD / "reports/e2e/kitpvp"
    output.mkdir(parents=True, exist_ok=True)
    started = time.monotonic()
    try:
        report = run(output, args.built_plugins)
    except Exception as error:
        report = {"status": "FAIL", "failure": str(error)}
        raise
    finally:
        report["fixtureSeconds"] = round(time.monotonic() - started, 1)
        (output / "report.json").write_text(json.dumps(report, indent=2) + "\n")
