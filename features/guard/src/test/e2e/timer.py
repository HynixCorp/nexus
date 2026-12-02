"""Positive control for the default timer threshold on the same client and Paper builds."""
from contextlib import ExitStack
import json
import os
import re
from pathlib import Path
import subprocess
import sys
import tempfile

here = Path(__file__).resolve().parent
sys.path.insert(0, str(here.parents[4] / "tools/bots"))
import local
from duels_fixture import FLAT

logs = local.BUILD / "reports/guard/timer"
logs.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(prefix="nexus-guard-timer-") as tmp, ExitStack() as stack:
    work = Path(tmp)
    plugins = work / "plugins"
    plugins.mkdir()
    fixture = {"plugins": {}}
    for module in ("platform/paper-core", "features/guard"):
        local.plugin(module, plugins, fixture)
    port = local.port()
    (work / "eula.txt").write_text("eula=true\n")
    clients = ("NexusTimer", "NexusControl")
    whitelist = [{"name": name, "uuid": local.offline_uuid(name)} for name in clients]
    (work / "whitelist.json").write_text(json.dumps(whitelist))
    (work / "server.properties").write_text(f"online-mode=false\nserver-ip=127.0.0.1\nserver-port={port}\n"
        "white-list=true\nenforce-secure-profile=false\nview-distance=3\nsimulation-distance=3\nspawn-protection=0\n" + FLAT)
    env = {k: v for k, v in os.environ.items() if not k.startswith("NEXUS_")}
    paperlog = logs / "paper.log"
    server = local.start(stack, ["java", "-XX:ActiveProcessorCount=2", "-Xmx850m",
        "-Dnexus.guard.trace=true", f"-DbundlerRepoDir={local.BUILD / 'paper-libraries'}", "-jar", local.runtime("paper"), "--nogui"],
        work, paperlog, env, console="stop")
    local.wait_for(server, paperlog, "Done (", 180)
    libs = str(local.BUILD / "install/bots/lib/*")
    sources = [here / "TimerClient.java", here / "ControlClient.java"]
    subprocess.run(["javac", "-proc:none", "-cp", libs, "-d", str(work), *sources], check=True)
    control = local.start(stack, ["java", "-Xmx256m", "-cp", str(work) + ":" + libs,
        "us.jcedeno.nexus.bots.ControlClient", str(port)], work, logs / "control.log", env)
    local.wait_for(server, paperlog, "NexusControl joined the game", 30)
    server.stdin.write("effect give NexusControl minecraft:levitation 6 0 true\n")
    server.stdin.flush()
    subprocess.run(["java", "-Xmx256m", "-cp", str(work) + ":" + libs, "us.jcedeno.nexus.bots.TimerClient", str(port)],
        timeout=65, check=True)
    assert control.wait(timeout=10) == 0, "normal client failed"
    text = paperlog.read_text()
    assert re.search(r"TRACE NexusControl .* (1[5-9][0-9]|2[0-3][0-9])$", text, re.M), "high-RTT control was not observed"
    assert "Guard alert NexusControl" not in text
    assert "Guard alert NexusTimer timer " in text, "missing positive control"
print("PASS scripted timer client alerted")
