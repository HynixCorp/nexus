# Headless multiplayer verification

## Run a scenario

From the repository root, use Java 25, the Gradle wrapper and Python 3.9+ on macOS or Linux. Run the local fixture where you have accepted the Minecraft server EULA. It writes `eula=true` in the disposable server directory.

```sh
python3 tools/bots/local.py fightclub
```

Add `--built-plugins` to exercise previously built module shadow jars while another workstream is compiling. JSON fixture metadata records the staged plugin SHA-256 values.

The same command accepts `uhc`, `meetup`, `hungergames`, `skywars`, `lobby` and `proxy`. It builds the scenario's shaded plugins and CLI, verifies the SHA-256 of Paper 26.3 build 273, and starts an offline server on loopback with two bots by default. Pass `--bots 8` for an eight-player fixture. A file lock serializes local fixture runs within the checkout. Each run creates a fresh temporary directory for worlds, plugins and configuration and removes it after the processes exit. Paper bootstrap libraries and server downloads are reusable under `tools/bots/build/`.

For `proxy`, install `nats-server` on PATH first (or install it in the module's build directory with the commands below). The fixture starts an isolated JetStream broker, Velocity 4.3.1 build 45 with NexusProxy, and one Paper lobby. Velocity uses modern forwarding and its static fallback lobby. One client assertion exercises the proxy's `/join` usage response, and another exercises the backend's `/nexus info`. The registry's control-plane endpoint is deliberately offline to exercise static fallback. Dynamic routing, waking and matchmaking require separate platform integration tests.

```sh
mkdir -p tools/bots/build/bin
GOBIN="$PWD/tools/bots/build/bin" go install github.com/nats-io/nats-server/v2@v2.12.4
python3 tools/bots/local.py proxy
```

To drive an already-running offline server, set `online-mode=false` and `enforce-secure-profile=false`, install NexusCore and the selected plugin, then run the following command.

```sh
./gradlew :tools:bots:run --args="scenario fightclub --host 127.0.0.1 --port 25565 --bots 8"
```

The CLI accepts 1–12 clients. Add the bot names to the server whitelist. The local fixture preloads the requested bots’ offline UUIDs. Set the game's start threshold, capacity and countdown to admit the intended roster. Built-in game scenarios expect a solo match and automatic standalone shutdown. The fixture sets short timers through `NEXUS_SETTINGS` and explicitly sets `uhc.auto-start=true` for the standalone UHC server. For UHC, Meetup, Hunger Games and SkyWars, the fixture waits for the first bot to observe combat opening, then uses the server console to teleport each opponent beside it once. This makes dispersed starts reproducible without requiring the bots to navigate terrain or bridge islands. FightClub clients approach each other inside their ring. The direct CLI has no access to the server console and performs no fixture placement. Melee damage, elimination, winner selection and recycle use the actual game rules. The clients do not implement full Minecraft physics or survival AI.

## Protocol selection

Checked on 2026-12-01. The latest OpenCollab release was `org.geysermc.mcprotocollib:protocol:26.3-4`. A `26.3-SNAPSHOT` was also listed. The release's `MinecraftCodec` declares protocol 777. Paper's build record identifies the server jar by SHA-256 `2279e4e07120679c8847eee24565b37494b8189b7fd9f33767a3757f2f041364`. The Gradle module resolves the pinned JVM client and its dependencies using a tool-local repository configuration. [Release metadata](https://repo.opencollab.dev/maven-releases/org/geysermc/mcprotocollib/protocol/maven-metadata.xml) · [Snapshot metadata](https://repo.opencollab.dev/maven-snapshots/org/geysermc/mcprotocollib/protocol/maven-metadata.xml) · [Release sources](https://repo.opencollab.dev/maven-releases/org/geysermc/mcprotocollib/protocol/26.3-4/protocol-26.3-4-sources.jar) · [Paper build 273](https://fill.papermc.io/v3/projects/paper/versions/26.3/builds/273)

Prismarine's PC supported-versions list ended at 26.1 when checked. A protocol-number entry for 26.3 alone does not supply the packet, chunk and entity definitions used by minecraft-protocol and Mineflayer. [Prismarine supported versions](https://github.com/PrismarineJS/minecraft-data/blob/master/data/pc/common/versions.json) · [26.3 tracking issue](https://github.com/PrismarineJS/minecraft-data/issues/1299)

## Scenario language and assertions

The built-ins are text files in `tools/bots/src/main/resources/scenarios/`. Supply `--script /absolute/path/to/file` with a scenario name to run a custom script. Write one command per line. Empty lines and lines beginning with `#` are ignored. Bots use names `NexusBot01` through `NexusBot12`. Single-client steps act on the first bot.

| Step | Effect |
| --- | --- |
| `join [spacing-ms]` | Connect every bot (the proxy fixture spaces loopback logins by 3.5 seconds) and require a play-state position packet and teleport acknowledgement for each. |
| `wait SECONDS CHANNEL REGEX` | Find the next matching packet on the witness client. Channels include `chat`, `title`, `subtitle`, `actionbar`, `boss`, `sidebar`, `menu`, `spawn` and `any`. A successful match advances the assertion cursor. |
| `command nexus info`, `chat hello` | Send an unsigned command or offline chat message. |
| `move DX DY DZ`, `jump`, `look YAW PITCH` | Send relative movement, a jump sequence, or rotation in degrees. |
| `use SLOT`, `click SLOT`, `close` | Select and use a zero-based hotbar slot, left-click a synchronized menu slot, or close the open menu. |
| `attack` | Look at the nearest tracked player and attack if within three blocks. |
| `fight SECONDS CHANNEL REGEX` | All clients approach and attack. Require the winner pattern and a damage packet attributable to another player. |
| `shutdown SECONDS` | Require all clients to disconnect and the endpoint to refuse a fresh connection. The fixture also requires a successful Paper process exit before cleanup. |

The ordered assertions retain the most recent 2,048 observations per bot to handle packets arriving between steps. The witness sees scoreboard team prefixes as the corresponding objective's sidebar lines. On a timeout, the report includes recent packets for diagnosis. The JSON uses one test case per executed step, with action, duration, status and observed evidence. The CLI prints a human-readable summary and exits nonzero on failure.

The local fixture saves `report.json`, `client.log`, `paper.log` and optional `velocity.log` and `nats.log` under `tools/bots/build/reports/e2e/<scenario>/`. Direct Gradle runs write `tools/bots/build/reports/e2e/<scenario>.json` by default. Use `--report /absolute/path.json` to select another destination. GitHub Actions runs each fixture nightly at 05:23 UTC and on manual dispatch, and uploads reports even when a scenario fails.

## Local run evidence · 2026-12-01

Two offline clients used Java 25 on macOS. Paper identified itself as `26.3-273-main@f9a9898`. Both clients completed configuration and entered play. In the lobby, the first bot received the `NEXUS / LOBBY` sidebar, used a hotbar item, received a synchronized inventory, clicked slot 20 and observed `NEXUS / Choose a mode`. The server browser opened as `NEXUS / Community servers`.

Three setup failures were reproduced during harness development. A new Paper instance defaulted to `white-list=true` and returned `You are not whitelisted on this server!`. The fixture now lists both offline UUIDs. Simultaneous loopback logins to Velocity returned `You are logging in too fast, try again later.`. The proxy script now spaces the two logins. Sending redundant movement after teleport acknowledgements without regular client tick-end packets produced `Invalid move player packet received`. The clients now acknowledge the teleport with the required coordinates and coalesce movement at client tick boundaries.

| Scenario | Local result | Client or server evidence |
| --- | --- | --- |
| FightClub, two clients | Passed | Title and boss bar `Starting in 5s`, title `Champion · NexusBot02`, 15 melee hits, clean exit |
| FightClub, eight clients | Passed | `8 acknowledged spawns`, `Champion · NexusBot01`, 105 melee hits, `Standalone match result for fightclub (8 players)`, clean exit |
| Meetup | Passed | `Match starts in 5`, `Fight!`, `[Game] Victory for NexusBot02!`, 14 melee hits, clean exit |
| Hunger Games | Passed | `The match starts in 5s.`, `Grace has ended. PvP is enabled.`, `[Game] Victory for NexusBot02!`, 51 melee hits, clean exit |
| SkyWars | Passed | Countdown title `5`, `The cages are open!`, `[SkyWars] Victory for NexusBot02!`, 13 melee hits, clean exit |
| Velocity → lobby | Passed | Both offline players spawned through modern forwarding. NexusProxy returned `Usage: /join <slug-or-host>` and NexusCore returned `[Nexus] local-dev (local-dev, lobby, dev) · Standalone`. |
| UHC | Failed during plugin disable | `[Nexus] Winner: NexusBot01`, 39 melee hits, a two-player result and process exit 0. Paper logged the exception below during shutdown. |
| Lobby | Passed | Two spawns, offline chat echo, lobby sidebar, game selector, slot-20 mode selection and server browser. |

Eight-player FightClub produced spawn-time movement corrections for some clients, for example `NexusBot03 moved too quickly! 35.5,69.0,-32.5`. All eight players remained admitted and the match completed. Reproduce with `python3 tools/bots/local.py fightclub --bots 8` and inspect `paper.log`.

### UHC shutdown defect

Run `python3 tools/bots/local.py uhc` with a fresh standalone Paper instance. The fixture enables automatic start, admits two players, opens PvP, and keeps both clients connected until the game recycles. In the observed run, both clients received the result and disconnected during shutdown. NexusUHC then attempted a player visibility update using the disabled plugin. The UHC shadow jar SHA-256 was `d65b82512ffc6c74a738de5581f12fe0e60b93df54ee2f21627c80dc842ed9cd`.

```text
[NexusCore] Standalone match result for uhc (2 players)
Stopping server
Error occurred while disabling NexusUHC v0.1.0-SNAPSHOT
java.lang.IllegalArgumentException: Plugin (NexusUHC) cannot be disabled
  CraftPlayer.hideEntity(CraftPlayer.java:1843)
  Player.hidePlayer(Player.java:2117)
  DefaultSpectatorService.sync(DefaultSpectatorService.java:44)
  DefaultSpectatorService.syncViewer(DefaultSpectatorService.java:37)
  DefaultSpectatorService.remove(DefaultSpectatorService.java:31)
  UhcMatch.close(UhcMatch.java:837)
  UhcPlugin.onDisable(UhcPlugin.java:53)
```

The final fixture checks the Paper log for Nexus plugin enable and disable exceptions, including when the JVM exits successfully. Applying that check to the retained logs failed UHC and passed the other four games.
