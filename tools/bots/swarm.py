#!/usr/bin/env python3
"""Run a disposable Paper swarm and preserve its server, client and JFR reports."""
import argparse
from contextlib import ExitStack
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from zipfile import ZipFile

from local import BUILD, HOST, ROOT, offline_uuid, plugin, port, runtime, start, stop, wait_for


def command(paper, text):
    paper.stdin.write(text + "\n")
    paper.stdin.flush()


def stage_combat(paper, count):
    # Preserve real scatter, then put a third of the roster into melee reach
    # on a flat platform. Leave the other players to exercise border damage.
    anchor = "execute as NexusSwarm001 at @s run "
    command(paper, anchor + "fill -22 198 -22 22 198 22 smooth_stone")
    for index in range(count // 3):
        x = (index // 2 % 7) * 6 - 18 + index % 2
        z = (index // 14) * 6 - 15
        command(paper, anchor + f"tp NexusSwarm{index + 1:03d} {x}.5 199 {z}.5")
        command(paper, f"give NexusSwarm{index + 1:03d} iron_sword")


def settings(args):
    if args.mode == "lobby":
        return {}
    overrides = {"auto-start": True, "min-players": args.players, "max-players": args.players,
                 "countdown-seconds": 5, "pvp-seconds": 12, "seed": "17", "pregen": False,
                 "nether": False, "border-start-size": 384, "border-final-size": 10,
                 "border-schedule": "35:100:10", "border-final-shrink-seconds": 15, "border-damage-per-block": 5,
                 "scatter-min-distance": 20, "final-heal-seconds": -1, "meetup-seconds": 65,
                 "match-limit-seconds": 115, "end-delay-seconds": 30}
    return {**{f"uhc.{key}": str(value).lower() for key, value in overrides.items()}, "game.mode": "solo"}


def run(args):
    reports = args.report.resolve()
    reports.mkdir(parents=True, exist_ok=True)
    manifest = {"mode": args.mode, "players": args.players, "local_bots": args.local_bots,
                "displays": not args.no_displays, "heap_mib": args.heap_mib, "processors": args.processors,
                "settings": settings(args), "plugins": {}}
    with tempfile.TemporaryDirectory(prefix="nexus-swarm-") as temp, ExitStack() as stack:
        paper = Path(temp)
        plugins = paper / "plugins"
        plugins.mkdir()
        names = ["NexusSwarm%03d" % index for index in range(1, args.players + 1)]
        (paper / "whitelist.json").write_text(json.dumps([{"name": name, "uuid": offline_uuid(name)} for name in names]))
        (paper / "eula.txt").write_text("eula=true\n")
        endpoint = args.port or port()
        (paper / "server.properties").write_text(
            f"server-ip={HOST}\nserver-port={endpoint}\nonline-mode=false\n"
            "white-list=true\nenforce-secure-profile=false\nview-distance=6\nsimulation-distance=4\n"
            f"spawn-protection=0\nallow-flight=true\nmax-players={args.players}\nlevel-seed=17\n"
            "pause-when-empty-seconds=-1\n")
        modules = {"core": "platform/paper-core", args.mode: "games/uhc" if args.mode == "uhc" else "lobby",
                   "cosmetics": "features/cosmetics"}
        for name, module in modules.items():
            if args.plugins:
                (jar,) = args.plugins.glob(f"nexus-{name}-*.jar")
                staged = Path(shutil.copy(jar, plugins))
                with ZipFile(staged) as archive:
                    if damaged := archive.testzip():
                        raise ValueError(f"Damaged plugin {staged}: {damaged}")
                manifest["plugins"][staged.name] = hashlib.sha256(staged.read_bytes()).hexdigest()
            else:
                plugin(module, plugins, manifest)
        if args.no_displays:
            lobby = plugins / "NexusLobby"
            lobby.mkdir()
            (jar,) = plugins.glob("nexus-lobby-*.jar")
            with ZipFile(jar) as archive:
                config = archive.read("config.yml").decode()
            for key in ("npcs", "leaderboards"):
                config = re.sub(rf"(?m)^{key}:\n(?:  [^\n]*\n)+", key + ": {}\n", config)
            (lobby / "config.yml").write_text(config)

        env = {key: value for key, value in os.environ.items() if not key.startswith("NEXUS_")}
        paper_env = dict(env, NEXUS_GAME_TYPE=args.mode, NEXUS_SETTINGS=json.dumps(manifest["settings"]))
        paper_log, swarm_log = reports / "paper.log", reports / "swarm.log"
        paper_jar = args.paper or runtime("paper")
        manifest["paper_sha256"] = hashlib.sha256(paper_jar.read_bytes()).hexdigest()
        (reports / "fixture.json").write_text(json.dumps(manifest, indent=2) + "\n")
        paper = start(stack, ["java", f"-XX:ActiveProcessorCount={args.processors}", "-Xms512m",
                              f"-Xmx{args.heap_mib}m", f"-Xlog:gc*:file={reports / 'gc.log'}:time,uptime,level",
                              f"-XX:StartFlightRecording=settings=profile,filename={reports / 'paper.jfr'},dumponexit=true,maxsize=256m",
                              f"-DbundlerRepoDir={args.libraries}", "-jar", paper_jar, "--nogui"],
                      Path(temp), paper_log, paper_env, console="stop")
        wait_for(paper, paper_log, "Done (", 180)
        for name in ("NexusCore", "NexusLobby" if args.mode == "lobby" else "NexusUHC", "NexusCosmetics"):
            wait_for(paper, paper_log, f"Enabling {name} ", 1)
        if "Incompatible server rules" in paper_log.read_text(errors="replace"):
            raise RuntimeError(f"Paper rejected the fixture rules; see {paper_log}")
        print(f"PAPER READY port={endpoint} local={args.local_bots} split={args.players - args.local_bots}", flush=True)
        swarm = start(stack, [args.bots, "swarm", "--port", str(endpoint), "--bots", str(args.local_bots),
                              "--mode", args.mode, "--seconds", str(args.seconds)],
                      ROOT, swarm_log, env)
        wait_for(swarm, swarm_log, "SWARM READY", 120)
        deadline = time.monotonic() + args.seconds + 15
        staged = False
        while swarm.poll() is None and paper.poll() is None and time.monotonic() < deadline:
            if args.mode == "uhc" and not staged and "PvP is now enabled" in swarm_log.read_text(errors="replace"):
                stage_combat(paper, args.players)
                staged = True
            command(paper, "mspt")
            command(paper, "tps")
            command(paper, "list")
            with (reports / "rss.tsv").open("a") as result:
                rss = subprocess.check_output(["ps", "-o", "rss=", "-p", str(paper.pid)], text=True).strip()
                result.write(f"{time.time_ns() // 1000000}\t{rss}\n")
            time.sleep(2)
        if swarm.poll() != 0:
            raise RuntimeError(f"Swarm exited {swarm.poll()}: {swarm_log.read_text(errors='replace')[-4000:]}")
        if args.mode == "uhc":
            log = swarm_log.read_text(errors="replace")
            if not staged or "Scatter is complete" not in log or "The border is moving" not in log:
                raise RuntimeError("UHC fixture did not observe scatter, PvP and border")
        stop(paper, "stop")
        if paper.returncode != 0 or not (reports / "paper.jfr").is_file():
            raise RuntimeError(f"Paper exited {paper.returncode}; see {paper_log}")
    print(f"PASS Paper swarm reports in {reports}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("uhc", "lobby"))
    parser.add_argument("--players", type=int, default=100)
    parser.add_argument("--local-bots", type=int, help="Start the other clients separately with --first LOCAL_BOTS+1")
    parser.add_argument("--seconds", type=int, default=180)
    parser.add_argument("--port", type=int)
    parser.add_argument("--heap-mib", type=int, default=3072)
    parser.add_argument("--processors", type=int, default=6)
    parser.add_argument("--no-displays", action="store_true", help="Disable lobby selectors and leaderboard holograms")
    parser.add_argument("--paper", type=lambda path: Path(path).resolve())
    parser.add_argument("--plugins", type=lambda path: Path(path).resolve(), help="Directory of flat, prebuilt plugin jars")
    parser.add_argument("--bots", type=lambda path: Path(path).resolve(), default=BUILD / "install/bots/bin/bots")
    parser.add_argument("--libraries", type=lambda path: Path(path).resolve(), default=BUILD / "paper-libraries")
    parser.add_argument("--report", type=Path, required=True)
    args = parser.parse_args()
    if args.local_bots is None:
        args.local_bots = args.players
    if not 1 <= args.local_bots <= args.players <= (100 if args.mode == "uhc" else 500):
        parser.error("Invalid local or total player count")
    if args.no_displays and args.mode != "lobby":
        parser.error("--no-displays is lobby-only")
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    run(args)


if __name__ == "__main__":
    main()
