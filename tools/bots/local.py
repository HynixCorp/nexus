#!/usr/bin/env python3
"""Build and exercise one isolated offline Paper instance (plus Velocity for proxy and moderation)."""
import argparse
import base64
import fcntl
from contextlib import ExitStack
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import socket
import subprocess
import tempfile
import sys
import time
import urllib.error
import urllib.request
import uuid
import zlib
from zipfile import BadZipFile, ZipFile

import walls_fixture
import bedwars_fixture

import arcade_fixture
import classic_modes
import races_fixture
import ctw_fixture
import defusal_fixture

MODULE = Path(__file__).resolve().parent
ROOT = MODULE.parents[1]
BUILD = MODULE / "build"
HOST = "127.0.0.1"
RUNTIMES = {
    "paper": ("26.3", 273, "2279e4e07120679c8847eee24565b37494b8189b7fd9f33767a3757f2f041364"),
    "velocity": ("4.3.1", 45, "0844bcabdcdb4f5b875906fd4c3365bc1bb76918e42bc595ed88ad195258dd75"),
}
SETTINGS = {
    "pillars": {"modifier": "only-blocks", "interval-ticks": 40, "seed": "17", "height": 6},
    "bedwars": bedwars_fixture.SETTINGS,
    "eggwars": bedwars_fixture.SETTINGS,
    "lobby": {},
    "walls": walls_fixture.SETTINGS,
    "lobby-storefront": {},
    "buildbattle": {"ballot-seconds": 5, "build-seconds": 10, "review-seconds": 5, "podium-seconds": 2},
    "proxy": {},
    "ctw": {},
    "defusal": defusal_fixture.SETTINGS,
    "bridge": {"goals-to-win": 2, "cage-seconds": 2, "mutator": "none"},
    "fightclub": {"countdown-seconds": 5, "duel-seconds": 80, "preparation-seconds": 2},
    "skywars": {"countdown-seconds": 5, "spawn-islands.solo": 2, "arena.side-islands": 0, "arena.island-gap": 3, "seed": "17"},
    "murdermystery": {"countdown-seconds": 4, "time-limit-seconds": 16},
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
    "survival": {}, "survival-moderation": {}, "survival-managed": {}, "equipment": {}, "moderation": {}, "social": {},
    "tntrun": {"arena.radius": 5, "modes.tntrun.layers": 2, "run.vanish-ticks": 6, "seed": "17"},
    "tnttag": {"arena.radius": 5, "tag.round-ticks": 200, "tag.pass-lock-ticks": 40, "seed": "17"},
})
SETTINGS.update(arcade_fixture.SETTINGS)
SETTINGS.update(races_fixture.SETTINGS)
# Scenarios whose assertions need more than the default two clients.
MIN_BOTS = {"spectators": 3, "survival-moderation": 3, "moderation": 3, "tntrun": 3}
MIN_BOTS["bedwars"] = MIN_BOTS["eggwars"] = 4
MIN_BOTS["murdermystery"] = 3
classic_modes.register(SETTINGS, MIN_BOTS)
# Scenarios played through Velocity with NexusProxy and a JetStream broker.
PROXIED = ("proxy", "moderation", "social")
# Scenarios backed by the control plane's development mode (and therefore a JetStream broker).
CONTROLLED = ("moderation", "social", "survival-managed")
# The moderation fixture's identities: the Paper server ID, the proxy ID, and the profile roles
# set through SetPlayerRoles before the clients join. Staff powers come from these roles through
# NexusProxy's and NexusCore's role bridges. PERMISSION_ONLY players get every nexus.moderation.*
# Velocity permission from the fixture plugin but no role, so the API must still refuse them.
MODERATION_SERVER = "e2e-paper"
MODERATION_PROXY = "e2e"
MODERATION_ROLES = {"NexusBot01": "moderator", "NexusBot03": "admin"}
MODERATION_PERMISSION_ONLY = ("NexusBot02",)
# The managed survival fixture: a Persistent MinecraftServer in the static catalog, owned by the first bot,
# with these members. The Paper server runs with that server's identity.
MANAGED_WORLD = "e2e-world"
MANAGED_MEMBERS = ("NexusBot02",)
MANAGED_SURVIVAL_CONFIG = """play-domain: play.nexus.example.test
dashboard-url: https://nexus.example.test/plans
members-url: https://nexus.example.test/servers/{id}
refresh-seconds: 5
"""
GO_TOOLS = {"controlplane": "./cmd/controlplane", "nexusctl": "./cmd/nexusctl",
            "moderation-token": "./internal/moderation/cmd/moderation-token"}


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



def offline_uuid(player):
    return str(uuid.UUID(bytes=hashlib.md5(f"OfflinePlayer:{player}".encode()).digest(), version=3))


def managed_catalog(work, owner, port):
    """The chart's templates plus one Persistent MinecraftServer owned by the first bot, Ready on the Paper port."""
    catalog = work / "catalog"
    catalog.mkdir()
    shutil.copy(ROOT / "deploy/helm/nexus/values.yaml", catalog / "00-chart-values.yaml")
    (catalog / "10-e2e-world.yaml").write_text(f"""apiVersion: nexus.jcedeno.us/v1alpha1
kind: MinecraftServer
metadata: {{name: {MANAGED_WORLD}}}
spec: {{serverID: {MANAGED_WORLD}, kind: Persistent, gameType: survival, templateRef: survival-vanilla, displayName: E2E World, ownerUUID: {owner}}}
status: {{phase: Ready, podIP: {HOST}, port: {port}}}
""")
    return catalog


def build_go_tools():
    """Build the control plane and the admin CLIs into the module's build directory.

    A machine without Go (such as a shared test runner) uses tools built for it elsewhere and copied into
    tools/bots/build/bin; the fixture then names each binary's age so a stale build is visible.
    """
    if shutil.which("go") is None:
        missing = [name for name in GO_TOOLS if not (BUILD / "bin" / name).is_file()]
        if missing:
            raise RuntimeError(f"Go is not installed and tools/bots/build/bin lacks {', '.join(missing)}")
        for name in GO_TOOLS:
            age = (time.time() - (BUILD / "bin" / name).stat().st_mtime) / 60
            print(f"Go is not installed; using prebuilt {name} ({age:.0f} minutes old)", flush=True)
        return
    for name, package in GO_TOOLS.items():
        subprocess.run(["go", "build", "-o", str(BUILD / "bin" / name), package], cwd=ROOT / "services", check=True)


def permissions_plugin(velocity_jar, plugins, work):
    """Compile the test-only Velocity permission plugin (tools/bots/fixtures) against the server jar."""
    classes = work / "e2e-permissions"
    classes.mkdir()
    source = MODULE / "fixtures/velocity-permissions/E2EPermissions.java"
    subprocess.run(["javac", "--release", "25", "-proc:none", "-cp", str(velocity_jar), "-d", str(classes), str(source)],
                   check=True)
    descriptor = {"id": "nexus-e2e-permissions", "name": "Nexus E2E Permissions", "version": "1.0.0",
                  "main": "us.jcedeno.nexus.bots.fixture.E2EPermissions", "dependencies": [], "authors": []}
    with ZipFile(plugins / "nexus-e2e-permissions.jar", "w") as archive:
        archive.writestr("velocity-plugin.json", json.dumps(descriptor))
        for compiled in sorted(classes.rglob("*.class")):
            archive.write(compiled, compiled.relative_to(classes).as_posix())


class ControlPlane:
    """The control plane in its Kubernetes-free development mode, with the credentials the fixture needs."""

    def __init__(self, stack, work, reports, env, nats_url, fixture, catalog=ROOT / "deploy/helm/nexus/values.yaml"):
        self.tools = BUILD / "bin"
        self.key = work / "jwt.key"
        # A base64 Ed25519 seed, one of the key formats the control plane accepts.
        self.key.write_text(base64.b64encode(secrets.token_bytes(32)).decode() + "\n")
        self.key.chmod(0o600)
        self.env = {k: v for k, v in env.items() if k != "KUBECONFIG"}
        self.url = f"http://{HOST}:{port()}"
        self.log = reports / "controlplane.log"
        command = [self.tools / "controlplane", "--kube=false", "--store=memory", f"--static-catalog={catalog}",
                   f"--jwt-private-key-file={self.key}", f"--nats-url={nats_url}", f"--addr={self.url[7:]}",
                   f"--metrics-addr={HOST}:{port()}", "--namespace=nexus", "--paper-moderation"]
        self.process = start(stack, command, work, self.log, self.env)
        deadline = time.monotonic() + 60
        while not self.ready():
            if self.process.poll() is not None or time.monotonic() > deadline:
                raise RuntimeError(f"Control plane did not become ready:\n{self.log.read_text(errors='replace')[-4000:]}")
            time.sleep(.2)
        fixture["controlplane"] = {"mode": "--kube=false --store=memory",
                                   "catalog": str(catalog.relative_to(ROOT)) if catalog.is_relative_to(ROOT) else catalog.name,
                                   "roles": {}}
        self.fixture = fixture["controlplane"]

    def ready(self):
        try:
            with urllib.request.urlopen(self.url + "/readyz", timeout=2) as response:
                return response.status == 200
        except OSError:
            return False

    def run(self, *command, token=None):
        env = dict(self.env, NEXUS_TOKEN=token) if token else self.env
        result = subprocess.run([str(part) for part in command], capture_output=True, text=True, env=env, timeout=60)
        if result.returncode:
            raise RuntimeError(f"{command[0].name} failed: {result.stderr.strip() or result.stdout.strip()}")
        return result.stdout.strip()

    def token(self, role, subject, *extra):
        return self.run(self.tools / "controlplane", "token", f"--jwt-private-key-file={self.key}", f"--role={role}",
                        f"--subject={subject}", "--ttl=2h", *extra)

    def staff_token(self, name):
        return self.run(self.tools / "moderation-token", "-private-key-file", self.key, "-name", name, "-ttl", "2h")

    def set_roles(self, roles):
        admin = self.token("admin", "admin:e2e-fixture")
        for player, role in roles.items():
            self.run(self.tools / "nexusctl", "-url", self.url, "players", "roles", "set", "-reason", "e2e fixture",
                     offline_uuid(player), role, token=admin)
            self.fixture["roles"][player] = role

    def call(self, method, payload, token, attempts=1):
        """One Connect JSON call on ServerService, retried while the catalog object is not yet projected."""
        request = urllib.request.Request(f"{self.url}/nexus.v1.ServerService/{method}", data=json.dumps(payload).encode(),
                                         headers={"Content-Type": "application/json", "Authorization": f"Bearer {token}"})
        for attempt in range(attempts):
            try:
                with urllib.request.urlopen(request, timeout=15) as response:
                    return json.loads(response.read() or b"{}")
            except urllib.error.HTTPError as error:
                detail = error.read().decode(errors="replace")
                if attempt + 1 == attempts or '"not_found"' not in detail:
                    raise RuntimeError(f"{method} failed with HTTP {error.code}: {detail}") from None
            time.sleep(.5)

    def update_server(self, server_id, actor, **changes):
        """UpdateServer as a trusted caller (an admin token), the way the lobby or dashboard changes a roster."""
        admin = self.token("admin", "admin:e2e-fixture")
        self.call("GetServer", {"id": server_id}, admin, attempts=60)
        server = self.call("UpdateServer", {"id": server_id, "actorUuid": actor, **changes}, admin)["server"]
        self.fixture.setdefault("updates", []).append({"server": server_id, **changes})
        return server

    def verify_log(self):
        text = self.log.read_text(errors="replace")
        if "DEVELOPMENT MODE" not in text:
            raise RuntimeError("The control plane did not log its development-mode warning")
        errors = [line for line in text.splitlines() if '"level":"ERROR"' in line]
        if errors:
            raise RuntimeError("Control plane errors: " + " | ".join(errors[:3]))


def verify_plugin_lifecycle(paper_log):
    lines = paper_log.read_text(errors="replace").splitlines()
    for i, line in enumerate(lines):
        if "Error occurred while disabling Nexus" in line or "Error occurred while enabling Nexus" in line:
            detail = lines[i + 1] if i + 1 < len(lines) else ""
            raise RuntimeError(f"{line.split('ERROR]: ')[-1]} — {detail}")


def run(name, count, reports, built_plugins, fixture):
    game = {"eggwars": "bedwars", "lobby-storefront": "lobby", "proxy": "lobby", "social": "moderation", "equipment": "survival", "survival-moderation": "survival", "survival-managed": "survival",
            "spectators": "uhc", "uhc-host": "uhc", "tntrun": "tntgames", "tnttag": "tntgames"}.get(name, name)
    if name in arcade_fixture.SETTINGS:
        game = "arcade"
    if name in classic_modes.MODES:
        game = classic_modes.MODES[name][0]
    if name in races_fixture.SETTINGS:
        game = "races"
    proxied, moderated, controlled = name in PROXIED, name in ("moderation", "social"), name in CONTROLLED
    managed = name == "survival-managed"
    # Moderation runs NexusCore alone: its /report, mute enforcement and events are the subject.
    module = None if moderated else "lobby" if game == "lobby" else f"games/{game}"
    if game == "survival":
        module = "servers/survival"
    tasks = [":tools:bots:installDist", ":platform:paper-core:shadowJar"]
    if module:
        tasks.append(":" + module.replace("/", ":") + ":shadowJar")
    if proxied:
        tasks.append(":proxy:velocity:shadowJar")
    if built_plugins:
        tasks = [":tools:bots:installDist"]
    subprocess.run([ROOT / "gradlew", "--console=plain", *tasks], cwd=ROOT, check=True)
    if controlled:
        build_go_tools()
    report = reports / "report.json"
    with tempfile.TemporaryDirectory(prefix="nexus-e2e-") as temp, ExitStack() as stack:
        work = Path(temp)
        paper = work / "paper"
        plugins = paper / "plugins"
        plugins.mkdir(parents=True)
        plugin("platform/paper-core", plugins, fixture)
        if module:
            plugin(module, plugins, fixture)
        backend = port()
        (paper / "eula.txt").write_text("eula=true\n")
        if managed:
            (plugins / "NexusSurvival").mkdir()
            (plugins / "NexusSurvival/config.yml").write_text(MANAGED_SURVIVAL_CONFIG)
        players = [f"NexusBot{i:02}" for i in range(1, count + 1)]
        whitelist = [{"name": player, "uuid": offline_uuid(player)} for player in players]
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
        if game == "buildbattle":
            overrides.update({"game.min-players": str(count), "game.countdown-seconds": "3"})
        if game == "skywars":
            overrides.update({"skywars.spawn-islands.solo": str(count), "skywars.min-players.solo": str(count)})
        if game == "tntgames":
            overrides.update({"game.mode": name, "game.min-players": str(count), "game.countdown-seconds": "3"})
        if game == "ctw":
            overrides.update({"game.mode": "blitz", "game.min-players": str(count), "game.countdown-seconds": "2"})
        if game == "murdermystery":
            overrides.update({"game.mode": "classic", "murdermystery.min-players.classic": str(count)})
        if game == "bedwars":
            overrides.update(bedwars_fixture.OVERRIDES)
            if name == "eggwars":
                overrides["game.mode"] = "eggwars-doubles"
        if game == "defusal":
            overrides.update(defusal_fixture.OVERRIDES)
        if game == "arcade":
            overrides.update(arcade_fixture.configure(name, count))
        if name in classic_modes.MODES:
            overrides["game.mode"] = classic_modes.MODES[name][1]
        if game == "walls":
            overrides.update(walls_fixture.OVERRIDES)
        if game == "races":
            overrides.update(races_fixture.overrides(name, count))
        fixture["settings"] = overrides
        env.update(NEXUS_GAME_TYPE=game, NEXUS_SETTINGS=json.dumps(overrides))
        if game in ("survival", "bedwars", "ctw") or name == "uhc-host":
            env.update(NEXUS_OWNER_UUID=whitelist[0]["uuid"],
                       NEXUS_SERVER_KIND="PERSISTENT" if game == "survival" else "CUSTOM_GAME")
        if game == "walls":
            env.update(NEXUS_OWNER_UUID=whitelist[0]["uuid"], NEXUS_SERVER_KIND="CUSTOM_GAME")
        secret = secrets.token_hex(24)
        paper_env, proxy_env, control = dict(env), dict(env), None
        if proxied:
            (paper / "config").mkdir()
            (paper / "config/paper-global.yml").write_text(
                f"proxies:\n  velocity:\n    enabled: true\n    online-mode: false\n    secret: {secret}\n")
        if proxied or controlled:
            broker = shutil.which("nats-server") or str(BUILD / "bin/nats-server")
            nats_port = port()
            nats_log = reports / "nats.log"
            nats = start(stack, [broker, "-a", HOST, "-p", str(nats_port), "-js", "-sd", str(work / "nats")],
                         work, nats_log, env)
            wait_for(nats, nats_log, "Server is ready", 15)
            nats_url = f"nats://{HOST}:{nats_port}"
        if proxied:
            # The proxy scenario keeps the control plane offline to exercise the static fallback lobby.
            proxy_env.update(NEXUS_NATS_URL=nats_url, NEXUS_METRICS_PORT="0",
                             NEXUS_CONTROLPLANE_URL=f"http://{HOST}:{port()}")
        if moderated:
            control = ControlPlane(stack, work, reports, env, nats_url, fixture)
            control.set_roles(MODERATION_ROLES)
            subject = f"server:{MODERATION_SERVER}"
            # Bound like the moderation-only token issued to a managed Paper workload. The development
            # mode accepts it although no MinecraftServer has that UID.
            paper_env.update(NEXUS_SERVER_ID=MODERATION_SERVER, NEXUS_CONTROLPLANE_URL=control.url,
                             NEXUS_TOKEN=control.token("server", subject, f"--server-uid=dev-{MODERATION_SERVER}"),
                             NEXUS_NATS_URL=nats_url, NEXUS_MODERATION_ENABLED="true",
                             NEXUS_AGENT_URL=f"http://{HOST}:{port()}")
            proxy_env.update(NEXUS_CONTROLPLANE_URL=control.url, NEXUS_PROXY_ID=MODERATION_PROXY,
                             NEXUS_TOKEN=control.token("proxy", f"proxy:{MODERATION_PROXY}"),
                             NEXUS_MODERATION_ENABLED="true",
                             NEXUS_MODERATION_STAFF_TOKEN=control.staff_token(f"proxy/{MODERATION_PROXY}"),
                             E2E_STAFF_PLAYERS=",".join(MODERATION_PERMISSION_ONLY))
        if managed:
            control = ControlPlane(stack, work, reports, env, nats_url, fixture,
                                   catalog=managed_catalog(work, whitelist[0]["uuid"], backend))
            owner = whitelist[0]["uuid"]
            control.update_server(MANAGED_WORLD, owner, addMemberUuids=[offline_uuid(p) for p in MANAGED_MEMBERS])
            # An unbound server:<id> token reads its own server. A token bound to the catalog object's UID would be
            # checked against the revocation generation that development-mode issuance advances at startup.
            paper_env.update(NEXUS_SERVER_ID=MANAGED_WORLD, NEXUS_CONTROLPLANE_URL=control.url,
                             NEXUS_TOKEN=control.token("server", f"server:{MANAGED_WORLD}"),
                             NEXUS_NATS_URL=nats_url, NEXUS_AGENT_URL=f"http://{HOST}:{port()}")
        jvm = ["java", "-XX:ActiveProcessorCount=2", "-Xms128m"]
        paper_log = reports / "paper.log"
        proc = start(stack, [*jvm, "-Xmx950m", f"-DbundlerRepoDir={BUILD / 'paper-libraries'}",
                            "-jar", runtime("paper"), "--nogui"], paper, paper_log, paper_env, console="stop")
        wait_for(proc, paper_log, "Done (", 180)
        endpoint = backend
        if proxied:
            proxy = work / "proxy"
            (proxy / "plugins").mkdir(parents=True)
            plugin("proxy/velocity", proxy / "plugins", fixture)
            jar = runtime("velocity")
            if moderated:
                permissions_plugin(jar, proxy / "plugins", work)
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
            velocity = start(stack, [*jvm, "-Xmx256m", "-jar", jar], proxy, velocity_log, proxy_env, console="shutdown")
            wait_for(velocity, velocity_log, "Done (", 75)
        cli = BUILD / "install/bots/bin/bots"
        client_log = reports / "client.log"
        clients = start(stack, [cli, "scenario", name, "--port", str(endpoint), "--bots", str(count), "--report", report],
                        work, client_log, env)
        deadline = time.monotonic() + 410
        # Keep arena generation, cages, scatter, PvP protection, damage and elimination real.
        # Move the two combatants into melee range once the client observes the start of combat.
        staged = False
        handled = set()
        while clients.poll() is None:
            if time.monotonic() >= deadline:
                raise RuntimeError("Client deadline expired")
            if fixture["teleport"] and not staged and game in ("uhc", "meetup", "skywars", "hungergames") and "E2E combat started" in client_log.read_text():
                for player in players[1:]:
                    proc.stdin.write(f"minecraft:execute at NexusBot01 run minecraft:tp {player} ~1 ~ ~\n")
                proc.stdin.flush()
                staged = True
            if managed:
                for request in re.findall(r"^E2E fixture (promote \w+)$", client_log.read_text(), re.M):
                    if request in handled:
                        continue
                    handled.add(request)
                    player = request.split()[1]
                    server = control.update_server(MANAGED_WORLD, whitelist[0]["uuid"],
                                                   addAdminMemberUuids=[offline_uuid(player)])
                    if offline_uuid(player) not in server.get("adminMemberUuids", []):
                        raise RuntimeError(f"UpdateServer did not confirm {player} as an admin: {server}")
                    proc.stdin.write(f"say E2E fixture promoted {player}\n")
                    proc.stdin.flush()
            if moderated:
                # A role granted mid-session must reach Velocity, Paper and the API without a relog.
                for request in re.findall(r"^E2E fixture (grant \w+ \w+)$", client_log.read_text(), re.M):
                    if request in handled:
                        continue
                    handled.add(request)
                    _, role, player = request.split()
                    control.set_roles({player: role})
                    proc.stdin.write(f"say E2E fixture granted {role} to {player}\n")
                    proc.stdin.flush()
            if not staged and game == "arcade":
                journal = client_log.read_text()
                if "E2E fixture arcade-tiles" in journal:
                    arcade_fixture.stage_tiles(proc.stdin, journal, players)
                    staged = True
            if not staged and name == "tnttag" and "E2E fixture tnttag-place" in client_log.read_text():
                proc.stdin.write("execute at NexusBot01 run tp NexusBot02 0.5 ~ 0.5\n"
                                 "execute at NexusBot01 run tp NexusBot01 -1.5 ~ 0.5\n")
                proc.stdin.flush()
                staged = True
            if name == "spectators" and "spectators-combat" not in handled:
                if "E2E fixture spectators-combat\n" in client_log.read_text():
                    # Scatter has finished. Keep the spectator test's melee inside UHC's flat clearing.
                    proc.stdin.write("minecraft:execute at NexusBot01 run minecraft:spreadplayers "
                                     "0 0 2 6 false @a[gamemode=survival]\n")
                    proc.stdin.flush()
                    handled.add("spectators-combat")
            if game == "walls":
                walls_fixture.stage(client_log.read_text(), proc.stdin, handled)
            if game == "bedwars":
                bedwars_fixture.stage_reports(client_log.read_text(), proc.stdin, handled)
            if game == "ctw":
                ctw_fixture.stage(client_log.read_text(), proc.stdin, handled)
            if game == "defusal":
                defusal_fixture.stage(client_log.read_text(), proc.stdin, handled)
            if name in classic_modes.MODES:
                classic_modes.stage(name, client_log.read_text(), proc.stdin, handled)
            if game == "races":
                races_fixture.stage(name, client_log.read_text(), proc.stdin, handled)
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
        if controlled:
            control.verify_log()
            result = json.loads(report.read_text())
            result["tests"].append({"action": "control plane development mode log check", "status": "PASS",
                                    "millis": 0, "evidence": "Development-mode warning logged, no ERROR records"})
            report.write_text(json.dumps(result, indent=2))
        if game not in ("lobby", "survival", "moderation"):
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
        for filename in ("report.json", "paper.log", "client.log", "velocity.log", "nats.log", "controlplane.log"):
            (reports / filename).unlink(missing_ok=True)
        fixture = {"paper": "26.3-273", "prebuilt": args.built_plugins, "plugins": {}}
        fixture["teleport"] = args.teleport
        if args.scenario in PROXIED:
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
