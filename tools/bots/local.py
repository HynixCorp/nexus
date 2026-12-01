#!/usr/bin/env python3
"""Build and exercise one isolated offline Paper instance (plus Velocity for proxy)."""
import argparse
import fcntl
from contextlib import ExitStack
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import signal
import socket
import subprocess
import tempfile
import sys
import time
import urllib.request
import uuid
import zlib
from zipfile import BadZipFile, ZipFile

MODULE = Path(__file__).resolve().parent
ROOT = MODULE.parents[1]
BUILD = MODULE / "build"
HOST = "127.0.0.1"
RUNTIMES = {
    "paper": ("26.3", 273, "2279e4e07120679c8847eee24565b37494b8189b7fd9f33767a3757f2f041364"),
    "velocity": ("4.3.1", 45, "0844bcabdcdb4f5b875906fd4c3365bc1bb76918e42bc595ed88ad195258dd75"),
}
SETTINGS = {
    "lobby": {},
    "proxy": {},
    "fightclub": {"countdown-seconds": 5, "duel-seconds": 80, "preparation-seconds": 2},
    "skywars": {"countdown-seconds": 5, "spawn-islands.solo": 2, "arena.side-islands": 0, "arena.island-gap": 3, "seed": "17"},
    "hungergames": {"min-players": 2, "radius": 64, "pedestals": 2, "lobby-countdown": 5,
                    "pedestal-countdown": 3, "grace-seconds": 2, "recycle-seconds": 3, "seed": "17"},
    "meetup": {"min-players": 2, "countdown-seconds": 5, "freeze-seconds": 3, "border-radius": 32},
    "uhc": {"auto-start": True, "min-players": 2, "countdown-seconds": 5, "pvp-seconds": 3, "seed": "17", "pregen": False,
            "nether": False, "border-start-size": 32, "border-final-size": 16, "border-schedule": "",
            "scatter-min-distance": 8, "final-heal-seconds": -1, "end-delay-seconds": 3},
}


SETTINGS.update({
    "uhc-host": dict(SETTINGS["uhc"], **{"auto-start": False, "combat-log-body": True,
                                         "disconnect-dq-seconds": 90}),
    "spectators": dict(SETTINGS["uhc"]),
    "survival": {}, "survival-moderation": {}, "equipment": {}, "moderation": {},
})
# Scenarios whose assertions need more than the default two clients.
MIN_BOTS = {"spectators": 3, "survival-moderation": 3}


def runtime(project):
    version, build, digest = RUNTIMES[project]
    cached = Path(os.getenv("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/run-task-jars"
    jar = cached / project / "jars" / version / f"{build}.jar"
    if not jar.is_file():
        jar = BUILD / "downloads" / f"{project}-{version}-{build}.jar"
        if not jar.is_file():
            jar.parent.mkdir(parents=True, exist_ok=True)
            url = f"https://fill-data.papermc.io/v1/objects/{digest}/{jar.name}"
            request = urllib.request.Request(url, headers={"User-Agent": "Nexus-E2E/1.0 (github.com/thejcedeno)"})
            with urllib.request.urlopen(request, timeout=60) as response, jar.with_suffix(".part").open("wb") as out:
                shutil.copyfileobj(response, out)
            jar.with_suffix(".part").replace(jar)
    if hashlib.sha256(jar.read_bytes()).hexdigest() != digest:
        raise ValueError(f"Invalid SHA-256 for {jar}")
    return jar


def port():
    with socket.socket() as sock:
        sock.bind((HOST, 0))
        return sock.getsockname()[1]


def stop(process, console=None):
    """Ask a server to save and exit through its console, then fall back to SIGTERM and SIGKILL.

    A JVM ended by SIGTERM still runs Paper's shutdown hook but reports status 143, so unwinding
    a fixture (an outer timeout, Ctrl-C, a budget) prefers the console command.
    """
    if process.poll() is None and console and process.stdin and not process.stdin.closed:
        try:
            process.stdin.write(console + "\n")
            process.stdin.flush()
            process.wait(timeout=45)
        except (BrokenPipeError, OSError, subprocess.TimeoutExpired):
            pass
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=20)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def start(stack, cmd, cwd, log, env, console=None):
    output = stack.enter_context(log.open("w"))
    proc = subprocess.Popen(cmd, cwd=cwd, stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT,
                            text=True, env=env)
    stack.callback(stop, proc, console)
    return proc


def wait_for(proc, log, needle, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if needle in log.read_text(errors="replace"):
            return
        if proc.poll() is not None:
            break
        time.sleep(.2)
    raise RuntimeError(f"Missing {needle!r} in {log}:\n{log.read_text(errors='replace')[-4000:]}")


def plugin(src, dest, fixture):
    directory = ROOT / src / "build/libs"
    for attempt in range(6):
        try:
            jars = list(directory.glob("*-all.jar"))
            if not jars:
                raise FileNotFoundError(f"No shadow jar in {directory}")
            (jar,) = jars
            staged = Path(shutil.copy(jar, dest))
            # A concurrent Gradle invocation may be rewriting the shared shadow jar.
            with ZipFile(staged) as archive:
                damaged = archive.testzip()
                if damaged:
                    raise BadZipFile(f"Invalid CRC for {damaged} in {jar}")
            fixture["plugins"][jar.name] = hashlib.sha256(staged.read_bytes()).hexdigest()
            return
        except (FileNotFoundError, EOFError, BadZipFile, zlib.error):
            if attempt == 5:
                raise
            if attempt == 3 and not fixture["prebuilt"]:
                task = ":" + src.replace("/", ":") + ":shadowJar"
                subprocess.run([ROOT / "gradlew", "--console=plain", task, "--rerun"], cwd=ROOT, check=True)
            time.sleep(2)



def verify_plugin_lifecycle(paper_log):
    lines = paper_log.read_text(errors="replace").splitlines()
    for i, line in enumerate(lines):
        if "Error occurred while disabling Nexus" in line or "Error occurred while enabling Nexus" in line:
            detail = lines[i + 1] if i + 1 < len(lines) else ""
            raise RuntimeError(f"{line.split('ERROR]: ')[-1]} — {detail}")


def run(name, count, reports, built_plugins, fixture):
    game = {"proxy": "lobby", "equipment": "survival", "survival-moderation": "survival",
            "spectators": "uhc", "uhc-host": "uhc"}.get(name, name)
    if name == "moderation":
        reason = ("cmd/controlplane always builds a Kubernetes client, a ServerTemplate/MinecraftServer/ServerFleet "
                  "informer cache and a Lease, even with --store=memory. Without a cluster it exits with "
                  "'load Kubernetes configuration: invalid configuration: no configuration has been provided'. "
                  "See docs/testing-e2e.md, Moderation through the proxy.")
        (reports / "report.json").write_text(json.dumps({"scenario": name, "status": "SKIP", "tests": [
            {"action": "report, mute, kick, ban through Velocity", "status": "SKIP", "evidence": reason}]}))
        print("SKIP", reason)
        sys.exit(77)
    module = "lobby" if game == "lobby" else f"games/{game}"
    if game == "survival":
        module = "servers/survival"
    tasks = [":tools:bots:installDist", ":platform:paper-core:shadowJar", ":" + module.replace("/", ":") + ":shadowJar"]
    if name == "proxy":
        tasks.append(":proxy:velocity:shadowJar")
    if built_plugins:
        tasks = [":tools:bots:installDist"]
    subprocess.run([ROOT / "gradlew", "--console=plain", *tasks], cwd=ROOT, check=True)
    report = reports / "report.json"
    with tempfile.TemporaryDirectory(prefix="nexus-e2e-") as temp, ExitStack() as stack:
        work = Path(temp)
        paper = work / "paper"
        plugins = paper / "plugins"
        plugins.mkdir(parents=True)
        plugin("platform/paper-core", plugins, fixture)
        plugin(module, plugins, fixture)
        backend = port()
        (paper / "eula.txt").write_text("eula=true\n")
        whitelist = []
        players = [f"NexusBot{i:02}" for i in range(1, count + 1)]
        for player in players:
            digest = hashlib.md5(f"OfflinePlayer:{player}".encode()).digest()
            whitelist.append({"name": player, "uuid": str(uuid.UUID(bytes=digest, version=3))})
        (paper / "whitelist.json").write_text(json.dumps(whitelist))
        (paper / "server.properties").write_text(f"server-ip={HOST}\nserver-port={backend}\nonline-mode=false\n"
            "white-list=true\nenforce-secure-profile=false\nview-distance=4\nsimulation-distance=3\nspawn-protection=0\n"
            "allow-flight=true\nmax-players=12\nlevel-seed=17\npause-when-empty-seconds=-1\n")
        # Ignore any managed-cluster credentials or identity inherited from the caller.
        env = {k: v for k, v in os.environ.items() if not k.startswith("NEXUS_")}
        overrides = {f"{game}.{k}": str(v).lower() for k, v in SETTINGS[name].items()}
        overrides.update({"game.mode": "solo", "game.recycle-seconds": "3"})
        if game in ("fightclub", "uhc", "hungergames", "meetup"):
            overrides[f"{game}.min-players"] = str(count)
        if game == "hungergames":
            overrides["hungergames.pedestals"] = str(count)
        if game == "skywars":
            overrides.update({"skywars.spawn-islands.solo": str(count), "skywars.min-players.solo": str(count)})
        fixture["settings"] = overrides
        env.update(NEXUS_GAME_TYPE=game, NEXUS_SETTINGS=json.dumps(overrides))
        if game == "survival" or name == "uhc-host":
            env.update(NEXUS_OWNER_UUID=whitelist[0]["uuid"],
                       NEXUS_SERVER_KIND="PERSISTENT" if game == "survival" else "CUSTOM_GAME")
        secret = secrets.token_hex(24)
        if name == "proxy":
            (paper / "config").mkdir()
            (paper / "config/paper-global.yml").write_text(
                f"proxies:\n  velocity:\n    enabled: true\n    online-mode: false\n    secret: {secret}\n")
        jvm = ["java", "-XX:ActiveProcessorCount=2", "-Xms128m"]
        paper_log = reports / "paper.log"
        proc = start(stack, [*jvm, "-Xmx950m", f"-DbundlerRepoDir={BUILD / 'paper-libraries'}",
                            "-jar", runtime("paper"), "--nogui"], paper, paper_log, env, console="stop")
        wait_for(proc, paper_log, "Done (", 180)
        endpoint = backend
        if name == "proxy":
            proxy = work / "proxy"
            (proxy / "plugins").mkdir(parents=True)
            plugin("proxy/velocity", proxy / "plugins", fixture)
            broker = shutil.which("nats-server") or str(BUILD / "bin/nats-server")
            nats_port = port()
            nats_log = reports / "nats.log"
            nats = start(stack, [broker, "-a", HOST, "-p", str(nats_port), "-js", "-sd", str(work / "nats")],
                         work, nats_log, env)
            wait_for(nats, nats_log, "Server is ready", 15)
            env.update(NEXUS_NATS_URL=f"nats://{HOST}:{nats_port}", NEXUS_METRICS_PORT="0",
                       NEXUS_CONTROLPLANE_URL=f"http://{HOST}:{port()}")
            jar = runtime("velocity")
            endpoint = port()
            with ZipFile(jar) as archive:
                config = archive.read("default-velocity.toml").decode()
            config = config.replace("0.0.0.0:25565", f"{HOST}:{endpoint}").replace("127.0.0.1:30066", f"{HOST}:{backend}")
            config = config.replace("online-mode = true", "online-mode = false").replace(
                "force-key-authentication = true", "force-key-authentication = false").replace(
                'player-info-forwarding-mode = "NONE"', 'player-info-forwarding-mode = "modern"')
            # Bots log in from one loopback address; Velocity's per-IP login rate limit would reject them.
            config = "\n".join("login-ratelimit = 0" if line.strip().startswith("login-ratelimit")
                               else line for line in config.splitlines()) + "\n"
            (proxy / "velocity.toml").write_text(config)
            (proxy / "forwarding.secret").write_text(secret)
            velocity_log = reports / "velocity.log"
            velocity = start(stack, [*jvm, "-Xmx256m", "-jar", jar], proxy, velocity_log, env, console="shutdown")
            wait_for(velocity, velocity_log, "Done (", 75)
        cli = BUILD / "install/bots/bin/bots"
        client_log = reports / "client.log"
        clients = start(stack, [cli, "scenario", name, "--port", str(endpoint), "--bots", str(count), "--report", report],
                        work, client_log, env)
        deadline = time.monotonic() + 410
        # Keep arena generation, cages, scatter, PvP protection, damage and elimination real.
        # Move the two combatants into melee range once the client observes the start of combat.
        staged = False
        while clients.poll() is None:
            if time.monotonic() >= deadline:
                raise RuntimeError("Client deadline expired")
            if fixture["teleport"] and not staged and game in ("uhc", "meetup", "skywars", "hungergames") and "E2E combat started" in client_log.read_text():
                for player in players[1:]:
                    proc.stdin.write(f"minecraft:execute at NexusBot01 run minecraft:tp {player} ~1 ~ ~\n")
                proc.stdin.flush()
                staged = True
            if not staged and name == "equipment" and "E2E equipment setup" in client_log.read_text():
                proc.stdin.write("execute at NexusBot01 run setblock ~1 ~ ~ minecraft:chest replace\n"
                                 "execute at NexusBot01 run item replace block ~1 ~ ~ container.0 with iron_helmet\n"
                                 "item replace entity NexusBot01 hotbar.1 with golden_apple\n"
                                 "item replace entity NexusBot01 hotbar.2 with bow\n"
                                 "give NexusBot01 arrow 4\n")
                proc.stdin.flush()
                staged = True
            time.sleep(.1)
        print(client_log.read_text(), flush=True)
        if clients.returncode:
            raise RuntimeError(f"{name} failed; logs in {reports}")
        if game == "survival":
            proc.stdin.write("stop\n")
            proc.stdin.flush()
            if proc.wait(timeout=60) != 0:
                raise RuntimeError("Console stop returned nonzero")
            shutdown = paper_log.read_text(errors="replace").partition("Stopping server")[2]
            if "I/O tasks" not in shutdown or "Exception" in shutdown:
                raise RuntimeError("Missing or exceptional shutdown sequence: " + shutdown[-2000:])
        if game not in ("lobby", "survival"):
            started = time.monotonic()
            if proc.wait(timeout=30) != 0:
                raise RuntimeError("Paper exited abnormally after the match")
            expected = f"Standalone match result for {game} ({count} players)"
            if expected not in paper_log.read_text(errors="replace"):
                raise RuntimeError(f"Missing roster confirmation in Paper log: {expected}")
            result = json.loads(report.read_text())
            result["tests"].append({"action": "standalone result and process exit", "status": "PASS",
                                    "millis": round((time.monotonic() - started) * 1000), "evidence": expected})
            report.write_text(json.dumps(result, indent=2))
            print(f"PASS {expected} · Paper exited with status 0")
    result = json.loads(report.read_text())
    lifecycle = {"action": "Paper plugin lifecycle log check", "millis": 0, "status": "PASS",
                 "evidence": "No plugin lifecycle errors"}
    try:
        verify_plugin_lifecycle(paper_log)
    except RuntimeError as error:
        lifecycle.update(status="FAIL", evidence=str(error))
        result["status"] = "FAIL"
        raise
    finally:
        result["tests"].append(lifecycle)
        report.write_text(json.dumps(result, indent=2))
        print(f"{lifecycle['status']} {lifecycle['action']} · {lifecycle['evidence']}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scenario", choices=SETTINGS)
    parser.add_argument("--teleport", action="store_true", help="place opponents in melee range once combat starts")
    parser.add_argument("--built-plugins", action="store_true",
                        help="use the existing module shadow jars without rebuilding them")
    parser.add_argument("--bots", type=int, choices=range(2, 13), default=2)
    args = parser.parse_args()
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    args.bots = max(args.bots, MIN_BOTS.get(args.scenario, 2))
    label = args.scenario if args.bots == 2 else f"{args.scenario}-{args.bots}"
    reports = BUILD / "reports/e2e" / label
    reports.mkdir(parents=True, exist_ok=True)
    with (BUILD / "local-e2e.lock").open("w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        report = reports / "report.json"
        for filename in ("report.json", "paper.log", "client.log", "velocity.log", "nats.log"):
            (reports / filename).unlink(missing_ok=True)
        fixture = {"paper": "26.3-273", "prebuilt": args.built_plugins, "plugins": {}}
        fixture["teleport"] = args.teleport
        if args.scenario == "proxy":
            fixture["velocity"] = "4.3.1-45"
        started = time.monotonic()
        try:
            run(args.scenario, args.bots, reports, args.built_plugins, fixture)
        except Exception as error:
            # Preserve client cases when startup or post-match process verification fails.
            result = json.loads(report.read_text()) if report.exists() else {
                "scenario": args.scenario, "protocol": 777, "bots": args.bots, "tests": []}
            if result.get("status") != "FAIL":
                result["status"] = "FAIL"
                result["tests"].append({"action": "local fixture", "status": "FAIL", "evidence": str(error)})
                report.write_text(json.dumps(result, indent=2))
            sys.exit(str(error))
        finally:
            if report.exists():
                result = json.loads(report.read_text())
                result["fixtureSeconds"] = round(time.monotonic() - started, 1)
                result["fixture"] = fixture
                report.write_text(json.dumps(result, indent=2) + "\n")
