#!/usr/bin/env python3
"""Run the ranked Duels scenario through the real control plane, JetStream, agent, Paper and Velocity."""

import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
from uuid import NAMESPACE_URL, uuid5
from zipfile import ZipFile

from local import BUILD, HOST, ROOT, ControlPlane, offline_uuid, plugin, port, runtime, start, wait_for, verify_plugin_lifecycle

SERVER = "e2e-duels"
GROUPS = {"solo-one": ((1,), (2,)), "solo-two": ((3,), (4,)), "parties": ((5, 6), (7, 8))}
JVM = ["java", "-XX:ActiveProcessorCount=2", "-Xms128m"]
FLAT = "level-type=minecraft:flat\ngenerator-settings=" + json.dumps({
    "biome": "minecraft:plains",
    "layers": [{"block": "minecraft:bedrock", "height": 1},
               {"block": "minecraft:dirt", "height": 2}, {"block": "minecraft:grass_block", "height": 1}],
}) + "\n"


def player(index):
    name = f"NexusBot{index:02}"
    return {"uuid": offline_uuid(name), "name": name}


def call(control, token, service, method, payload):
    request = urllib.request.Request(f"{control.url}/nexus.v1.{service}/{method}", data=json.dumps(payload).encode(),
                                     headers={"Content-Type": "application/json", "Authorization": f"Bearer {token}"})
    with urllib.request.urlopen(request, timeout=15) as response:
        return json.load(response)


def enqueue(control, token, group):
    for party in GROUPS[group]:
        roster = [player(index) for index in party]
        if len(roster) == 2:
            invitation = call(control, token, "PlayerService", "InviteToParty",
                              {"leaderUuid": roster[0]["uuid"], "invitee": roster[1]})["party"]
            call(control, token, "PlayerService", "AcceptPartyInvite",
                 {"playerUuid": roster[1]["uuid"], "partyId": invitation["id"]})
        reply = call(control, token, "MatchmakingService", "Enqueue",
                     {"gameType": "duels", "mode": "ranked", "players": roster})
        if not reply["ticketId"]:
            raise RuntimeError(f"No real matchmaking ticket for {group}")


def catalog(work):
    directory = work / "catalog"
    directory.mkdir()
    shutil.copy(ROOT / "deploy/helm/nexus/values.yaml", directory / "00-chart-values.yaml")
    (directory / "10-duels.yaml").write_text(f"""apiVersion: nexus.jcedeno.us/v1alpha1
kind: MinecraftServer
metadata: {{name: {SERVER}}}
spec: {{serverID: {SERVER}, kind: Minigame, gameType: duels, templateRef: duels, fleet: duels-ranked, displayName: E2E Duels, settings: {{game.mode: ranked}}}}
status: {{phase: Ready, podIP: {HOST}, port: 25565}}
""")
    return directory


def verify(control, token, paper_log):
    groups = {frozenset(player(i)["name"] for party in sides for i in party):
              {frozenset(player(i)["name"] for i in party) for party in sides} for sides in GROUPS.values()}
    results = {}
    for participants, winners in re.findall(r"Duels result [0-9a-f-]+ mode=ranked participants=\[([^]]*)\] winners=\[([^]]*)\]",
                                            paper_log.read_text()):
        roster = frozenset(participants.split(", "))
        winner = frozenset(winners.split(", "))
        if roster not in groups or roster in results or winner not in groups[roster]:
            raise RuntimeError(f"Unexpected roster or winning team: {participants} / {winners}")
        results[roster] = winner
    if results.keys() != groups.keys():
        raise RuntimeError(f"Expected three ranked match results, received {results}")
    deadline = time.monotonic() + 20
    while True:
        consistent = True
        for index in range(1, 9):
            ref = player(index)
            stats = call(control, token, "PlayerService", "GetStats", {"uuid": ref["uuid"], "gameType": "duels"})
            deltas = {row["key"]: int(row.get("value", 0)) for row in stats.get("stats", {}).get("stats", [])}
            won = any(ref["name"] in winner for winner in results.values())
            if deltas.get("games_played", 0) != 1 or deltas.get("wins", 0) != int(won) or deltas.get(
                    "wins_classic" if won else "losses_classic", 0) != 1:
                consistent = False
        if consistent:
            break
        if time.monotonic() >= deadline:
            raise RuntimeError("Control plane did not ingest exactly one result per fighter")
        time.sleep(.25)
    print("PASS ranked rosters, winning sides and per-player stats confirmed by the control plane")
    # Progression and the aggregate stats service consume the stream independently.
    ratings = {}
    deadline = time.monotonic() + 20
    while len(ratings) < 8:
        for index in range(1, 9):
            ref = player(index)
            if ref["name"] in ratings:
                continue
            try:
                reply = call(control, token, "ProgressionService", "GetProgressionProfile",
                             {"playerUuid": ref["uuid"], "actorUuid": ref["uuid"]})
            except urllib.error.HTTPError as error:
                if error.code == 404:
                    continue
                raise
            rank = next((rank for rank in reply["profile"].get("ranks", [])
                         if rank["gameType"] == "duels" and rank["mode"] == "ranked"), None)
            if rank is None:
                continue
            if rank.get("matches") != 1:
                raise RuntimeError(f"Expected one ranked match for {ref['name']}: {rank}")
            ratings[ref["name"]] = rank["rating"]
        if len(ratings) < 8:
            if time.monotonic() >= deadline:
                raise RuntimeError(f"Expected rated results for all eight clients: {ratings}")
            time.sleep(.25)
    for roster, winners in results.items():
        if min(ratings[name] for name in winners) <= max(ratings[name] for name in roster - winners):
            raise RuntimeError(f"Ranked ratings did not follow the winning side: {ratings}")
    print("PASS progression rating recorded for all eight players")
    return {",".join(sorted(roster)): sorted(winner) for roster, winner in results.items()}


def require_free_ports():
    with ExitStack() as stack:
        for number in [25565, 9100, 9101]:
            listener = stack.enter_context(socket.socket())
            listener.bind((HOST, number))


def run(reports, prebuilt):
    require_free_ports()
    tasks = [":tools:bots:installDist"]
    if not prebuilt:
        tasks.extend([":platform:paper-core:shadowJar", ":games:duels:shadowJar", ":proxy:velocity:shadowJar"])
    subprocess.run([ROOT / "gradlew", "--console=plain", *tasks], cwd=ROOT, check=True)
    env = {key: value for key, value in os.environ.items() if not key.startswith(("NEXUS_", "KUBERNETES_"))}
    repo = f"-DbundlerRepoDir={BUILD / 'paper-libraries'}"
    fixture = {"plugins": {}, "prebuilt": prebuilt}
    with tempfile.TemporaryDirectory(prefix="nexus-e2e-duels-") as temporary, ExitStack() as stack:
        work = Path(temporary)
        paper = runtime("paper")
        velocity = runtime("velocity")
        broker_port = port()
        nats_url = f"nats://{HOST}:{broker_port}"
        broker_log = reports / "nats.log"
        broker = start(stack, [shutil.which("nats-server") or BUILD / "bin/nats-server",
                              "-a", HOST, "-p", str(broker_port), "-js", "-sd", str(work / "nats")], work, broker_log, env)
        wait_for(broker, broker_log, "Server is ready", 15)
        control = ControlPlane(stack, work, reports, env, nats_url, fixture, catalog(work))
        proxy_token = control.token("proxy", "proxy:e2e-duels")
        # Match the static catalog's derived UID and the first issued generation.
        uid = uuid5(NAMESPACE_URL, f"nexus-static-catalog:MinecraftServer/nexus/{SERVER}")
        result_token = control.token("server", f"server:{SERVER}", f"--server-uid={uid}", "--generation=1")
        token_file = work / "duels-token"
        token_file.write_text(result_token)
        token_file.chmod(0o600)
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
        staging = start(stack, [*JVM, "-Xmx600m", repo, "-jar", paper, "--nogui"], stage, stage_log, env, console="stop")

        packaged = work / "packaged"
        packaged.mkdir()
        game = work / "duels"
        config = game / "plugins/NexusDuels"
        config.mkdir(parents=True)
        source = (ROOT / "games/duels/src/main/resources/config.yml").read_text()
        (config / "config.yml").write_text(source.replace("  best-of: 3", "  best-of: 1").replace(
            "  time-limit-seconds: 180", "  time-limit-seconds: 50"))
        (game / "server.properties").write_text("pause-when-empty-seconds=-1\n" + FLAT)
        plugin("platform/paper-core", packaged, fixture)
        plugin("games/duels", packaged, fixture)
        settings = {"game.mode": "ranked", "duels.arenas": "3", "duels.countdown-seconds": "1"}
        paper_env = dict(env, NEXUS_NATS_URL=nats_url, NEXUS_CONTROLPLANE_URL=control.url,
                         NEXUS_TOKEN_FILE=str(token_file), NEXUS_SERVER_ID=SERVER, NEXUS_SERVER_KIND="MINIGAME", NEXUS_GAME_TYPE="duels",
                         NEXUS_TEMPLATE="duels", NEXUS_FLEET="duels-ranked", NEXUS_MAX_PLAYERS="12",
                         NEXUS_DATA_DIR=str(game), NEXUS_PLUGIN_DIR=str(packaged), NEXUS_VELOCITY_SECRET=secret,
                         NEXUS_POD_IP=HOST, NEXUS_SETTINGS=json.dumps(settings),
                         NEXUS_PLUGINS=",".join(jar.name for jar in sorted(packaged.glob("*.jar"))))
        paper_log = reports / "paper.log"
        agent = start(stack, [BUILD / "bin/agent", "run", "--", *JVM, "-Xmx950m", repo, "-jar", paper, "--nogui"],
                      game, paper_log, paper_env)
        wait_for(staging, stage_log, "Done (", 180)
        wait_for(agent, paper_log, "Done (", 180)
        deadline = time.monotonic() + 15
        while True:
            try:
                with urllib.request.urlopen(f"http://{HOST}:9101/readyz", timeout=2):
                    break
            except OSError:
                if time.monotonic() >= deadline:
                    raise
                time.sleep(.25)

        proxy = work / "proxy"
        (proxy / "plugins").mkdir(parents=True)
        plugin("proxy/velocity", proxy / "plugins", fixture)
        proxy_port = port()
        with ZipFile(velocity) as archive:
            text = archive.read("default-velocity.toml").decode()
        text = text.replace("0.0.0.0:25565", f"{HOST}:{proxy_port}").replace("127.0.0.1:30066", f"{HOST}:{stage_port}")
        text = text.replace("online-mode = true", "online-mode = false").replace(
            "force-key-authentication = true", "force-key-authentication = false").replace(
            'player-info-forwarding-mode = "NONE"', 'player-info-forwarding-mode = "modern"')
        text = re.sub(r"(?m)^login-ratelimit = .*", "login-ratelimit = 0", text)
        (proxy / "velocity.toml").write_text(text)
        (proxy / "forwarding.secret").write_text(secret)
        proxy_env = dict(env, NEXUS_NATS_URL=nats_url, NEXUS_CONTROLPLANE_URL=control.url,
                         NEXUS_TOKEN=proxy_token, NEXUS_METRICS_PORT="0", NEXUS_PROXY_ID="e2e-duels")
        proxy_log = reports / "velocity.log"
        edge = start(stack, [*JVM, "-Xmx280m", "-jar", velocity], proxy, proxy_log, proxy_env, console="shutdown")
        wait_for(edge, proxy_log, "Done (", 75)

        client_log = reports / "client.log"
        clients = start(stack, [*JVM, "-Xmx384m", "-cp", str(BUILD / "install/bots/lib/*"),
                                 "us.jcedeno.nexus.bots.DuelsScenario", str(proxy_port)], work, client_log, env)
        handled = set()
        deadline = time.monotonic() + 240
        while clients.poll() is None:
            if time.monotonic() > deadline:
                raise RuntimeError("Duels bot deadline expired")
            for group in re.findall(r"(?m)^E2E fixture enqueue ([a-z-]+)$", client_log.read_text()):
                if group not in handled:
                    enqueue(control, proxy_token, group)
                    handled.add(group)
            time.sleep(.12)
        print(client_log.read_text(), flush=True)
        if clients.returncode:
            raise RuntimeError("Duels clients failed. See client.log.")
        results = verify(control, proxy_token, paper_log)
        control.verify_log()
    verify_plugin_lifecycle(paper_log)
    return {"status": "PASS", "mode": "ranked", "results": results, "fixture": fixture}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--built-plugins", action="store_true")
    args = parser.parse_args()
    output = BUILD / "reports/e2e/duels-8"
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
