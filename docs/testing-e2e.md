# Headless multiplayer verification

Real protocol clients (MCProtocolLib, protocol 777) join an isolated offline Paper 26.3 server, and Velocity 4.3.1 for the proxy scenario. They play scripted scenarios and assert on what a player would see: chat, titles, boss bars, sidebars, menus, dialogs, positions, inventories, entity spawns and disconnects.

## Run a scenario

From the repository root, use Java 25, the Gradle wrapper and Python 3.9+ on macOS or Linux. Run the local fixture where you have accepted the Minecraft server EULA. It writes `eula=true` in the disposable server directory.

```sh
python3 tools/bots/local.py fightclub
```

The fixture builds the scenario's shaded plugins and the client CLI, and verifies the SHA-256 of Paper 26.3 build 273. It then starts an offline server on loopback with two bots by default. Pass `--bots N` (2–12) for a larger roster. `spectators`, `survival-moderation` and `moderation` always use at least three clients. Add `--built-plugins` to stage previously built shadow jars when another workstream is compiling. The JSON fixture metadata records the staged plugin SHA-256 values. Add `--teleport` to place opponents next to the first bot once combat starts, as a fallback when organic navigation is not the subject of the run.

A file lock (`tools/bots/build/local-e2e.lock`) serializes fixture runs within the checkout, including runs started by other agents. Each run creates a fresh temporary directory for worlds, plugins and configuration, and removes it after the processes exit. When unwinding, the fixture sends `stop` to Paper and `shutdown` to Velocity, and uses SIGTERM, then SIGKILL, only if the console does not answer. Paper bootstrap libraries and server downloads are reused from `tools/bots/build/`.

### Release smoke

```sh
tools/bots/release-smoke.sh            # every scenario serially, then FightClub with 8 clients
E2E_BUDGET_SECONDS=5400 tools/bots/release-smoke.sh
```

The script runs one fixture at a time within a shared time budget (default 3600 s). It prints a Markdown table of results and wall-clock seconds, including any time spent waiting for the fixture lock, and writes the table to `tools/bots/build/reports/e2e/summary.md`. Exit status 77 from a fixture is reported as `SKIP`. Any `FAIL`, `TIMEOUT` or `BUDGET EXHAUSTED` makes the script exit nonzero. GitHub Actions (`.github/workflows/e2e.yml`) builds every plugin jar, the bot client and the Go tools (including the pod agent and `nats-server`) into `tools/bots/build/bin`, then runs it with `--built-plugins` nightly at 05:23 UTC and on manual dispatch. It adds the table to the job summary and uploads `tools/bots/build/reports/e2e/` even when a scenario fails.

### Proxy prerequisites

For `proxy` and `moderation`, put `nats-server` on PATH or install it in the module's build directory. The fixture starts an isolated JetStream broker, Velocity with NexusProxy and modern forwarding, and one Paper server. For `proxy`, the registry's control-plane endpoint is deliberately offline to exercise the static fallback lobby. `moderation` also needs Go and `javac` (see [Moderation through the proxy](#moderation-through-the-proxy)). `survival-managed` needs `nats-server` and Go but no Velocity (see [Managed survival roster](#managed-survival-roster)).

```sh
mkdir -p tools/bots/build/bin
GOBIN="$PWD/tools/bots/build/bin" go install github.com/nats-io/nats-server/v2@v2.12.4
python3 tools/bots/local.py proxy
```

### Driving another server

To drive an already-running offline server, set `online-mode=false` and `enforce-secure-profile=false`, install NexusCore and the selected plugin, whitelist `NexusBot01`… and run:

```sh
./gradlew :tools:bots:run --args="scenario fightclub --host 127.0.0.1 --port 25565 --bots 8"
```

The direct CLI has no server console. It performs no fixture setup (chests, placement) and no process checks.

## What the fixture configures

| Scenario | Game plugin | Fixture setup |
| --- | --- | --- |
| `fightclub` | FightClub | 5 s countdown, 2 s preparation |
| `meetup` | Meetup | 5 s countdown, 3 s freeze. Meetup clamps `border-radius` to 100–150, so spawns are about 125 blocks apart and the bots walk in. |
| `hungergames` | Hunger Games | radius 64, one pedestal per bot, 2 s grace, seed 17 |
| `skywars` | SkyWars | one spawn island per bot, no side islands, 3-block gap, seed 17 |
| `uhc`, `spectators` | UHC | `auto-start`, 3 s PvP grace, no pregeneration or nether, 32-block border shrinking to 16, 3 s end delay |
| `uhc-host` | UHC | Custom game owned by `NexusBot01`, manual start, combat-log bodies, 90 s disconnect grace |
| `survival`, `equipment`, `survival-moderation` | NexusSurvival | Persistent world owned by `NexusBot01`, standalone (no control plane) |
| `survival-managed` | NexusSurvival | Managed world `e2e-world` from the control plane's development mode, owned by `NexusBot01` with member `NexusBot02`. See [Managed survival roster](#managed-survival-roster). |
| `lobby`, `proxy` | NexusLobby | Standalone lobby, plus Velocity and NATS for `proxy` |
| `moderation` | NexusCore only | Control plane in development mode, Velocity with moderation. Staff powers come from profile roles; a test permission plugin gives one role-less player the staff commands. See [Moderation through the proxy](#moderation-through-the-proxy). |

All game settings go through `NEXUS_SETTINGS`, with `game.mode=solo` and `game.recycle-seconds=3`. Minimum and maximum players follow `--bots`. Inherited `NEXUS_*` variables are removed so a fixture never reaches a real cluster. In `equipment`, the fixture's console places a chest containing an iron helmet and gives the bot a golden apple, a bow and arrows. For minigames, the fixture requires `Standalone match result for <game> (<N> players)` in the Paper log and a zero exit after recycle. For survival, it sends `stop` on the console and requires exit 0, the `RegionFile I/O tasks` line and no exception after `Stopping server`. Every fixture fails when the Paper log contains a Nexus plugin enable or disable error.

## Client behaviour

The clients acknowledge teleports, send tick-end packets, answer pings and chunk batches, track players, entities, world-border centre, inventories, menus and dialogs, and decode chunk sections to keep a collision map. They do not simulate full physics.

- **Navigation.** `fight` and `fight-to-spectator` steer each bot to the nearest tracked opponent with a bounded best-first walk over loaded blocks (steps up one block, drops up to two). A bot climbs before crossing a lip and walks over the lower cell's centre before dropping. Moving diagonally down clips the block being left, which makes Paper send the bot back. Cells that cause a correction are skipped for 6 s. A bot that makes no progress for 4 s hops. A bot with no opponent within tracking range (48 blocks) walks to the world-border centre. SkyWars bots bridge with stone from their island chests.
- **Menus.** Clicks are spaced at least 300 ms apart, because NexusCore drops clicks that arrive within `menus.click-cooldown-millis` (160 ms) of the previous one.
- **Text.** Components are flattened to plain text. Vanilla translation keys are kept, followed by their arguments, for example `multiplayer.disconnect.banned.reason release-visitor-ban`.

## Scenario language and assertions

The built-ins are text files in `tools/bots/src/main/resources/scenarios/`. Supply `--script /absolute/path/to/file` with a scenario name to run a custom script. Write one command per line. Empty lines and lines starting with `#` are ignored. Bots are named `NexusBot01` through `NexusBot12`. Single-client steps act on the current actor (the first bot unless `actor` changed it). Waits search the actor's packet journal after its assertion cursor and move the cursor to the match.

| Step | Effect |
| --- | --- |
| `join [spacing-ms]` | Connect every bot (optionally spaced) and require a play-state position and teleport acknowledgement for each |
| `actor N` | Make bot N the actor and witness for the following steps |
| `wait SECONDS CHANNEL REGEX` | Find the next match (case-insensitive) on `chat`, `title`, `subtitle`, `actionbar`, `boss`, `sidebar`, `menu`, `dialog`, `spawn`, `position`, `effect`, `projectile`, `body-added`, `body-removed`, `disconnect` or `any`. A `disconnect` match marks the actor as expected offline. |
| `mark` | Move the actor's cursor to now, so only later packets match |
| `fixture REQUEST` | Ask the local fixture for an out-of-band step, such as `promote NexusBot02` in `survival-managed`. The client prints `E2E fixture REQUEST` and continues. Wait for the step's in-world effect next. |
| `command TEXT`, `chat TEXT` | Send an unsigned command or offline chat message |
| `move DX DY DZ`, `jump`, `look YAW PITCH`, `attack` | Relative movement, a jump arc, rotation, or one melee attack on the nearest player within 3 blocks |
| `use SLOT`, `click SLOT`, `close` | Use a hotbar slot (0–8), left-click a synchronized menu slot, or close the menu |
| `slot N TEXT` | Require the open menu's slot N name or lore to contain TEXT |
| `absent SECONDS CHANNEL REGEX` | Require that the actor sees no match after its cursor for the whole window, for example chat that a mute blocked |
| `pause SECONDS` | Wait up to 60 s while every expected client stays connected |
| `submit TEXT` | Submit the open dialog with `value=TEXT` |
| `fight SECONDS CHANNEL REGEX` | All bots navigate and attack until the winner pattern appears. Requires at least one melee hit from another player. |
| `fight-to-spectator SECONDS` | All bots fight until one is in spectator mode, then make it the actor |
| `body-reconnect N` | Disconnect bot N, require the actor to see a mannequin combat body spawn, reconnect bot N and require that same body to despawn |
| `rejoin`, `reject REGEX` | Reconnect the disconnected actor and require it to spawn, or to be refused with a reason matching REGEX |
| `chest`, `loot ITEM`, `equip-item ITEM`, `inventory SLOT ITEM` | Open the nearest chest (dropping and walking into reach), shift-click an item by protocol ID into the inventory, shift-click it into its equipment slot, or require an inventory slot to hold an item |
| `consume SLOT`, `shoot SLOT` | Hold use on a hotbar item for 2.2 s or 1.2 s, then release |
| `bridge-supplies` | Each bot loots stone from its island chest and starts bridging toward opponents |
| `populate-browser` | Create 28 public servers through the standalone lobby's template dialog |
| `shutdown SECONDS` | Require every client to be disconnected and the endpoint to refuse new connections |

Any step fails when a bot that is not expected to be offline has disconnected. The journal keeps the last 2,048 observations per bot. A failed step's evidence includes the actor's 16 most recent packets, and for fights, each bot's position, tracked players, attacks and hits received. The JSON report has one test case per step with action, duration, status and evidence, plus the fixture's process and lifecycle checks and `fixtureSeconds`. The local fixture saves `report.json`, `client.log`, `paper.log` and, where they apply, `velocity.log` and `nats.log` under `tools/bots/build/reports/e2e/<scenario>[-<bots>]/`.

### Scenario catalog

| Scenario | Asserts |
| --- | --- |
| `fightclub` | Countdown title and boss bar, round start, melee to `Champion · NexusBot..`, shutdown and recycle |
| `meetup`, `hungergames`, `uhc` | Countdown, PvP/grace end, organic approach, melee winner, standalone result and exit |
| `skywars` | Cage countdown and release, chest looting and bridging between islands, melee winner |
| `spectators` | Three-player UHC. After the first elimination, `/spec` opens **Spectate a Player**, the slot lists a living contender, and clicking it teleports the spectator. The match then finishes. |
| `uhc-host` | Owner opens `/host`, toggles CutClean in **UHC Scenarios**, starts from the checklist's confirmation, sees scatter and PvP. A contender disconnects and leaves a combat body, then reconnects within the disqualification grace, and the body despawns. The match finishes. |
| `survival` | A visitor cannot use `/gamerule`. The owner toggles PvP in **World settings**, sets the MOTD through a dialog and adds a member by username. |
| `survival-moderation` | Owner promotes `NexusBot02` member → admin. The admin's `/ban` and `/kick` against the owner are refused. The admin kicks visitor `NexusBot03`, who rejoins. The owner bans the visitor, and the ban is enforced at login. After `/pardon` the visitor rejoins and cannot see `/ban`. |
| `survival-managed` | The owner's `/server` roster comes from `GetServer`: `NexusBot02` is listed as a member, and **Change members and admins** points to **My Servers → Members & whitelist** in the lobby and sends the dashboard link. The member cannot see `/ban`. After the fixture promotes `NexusBot02` through `UpdateServer` with an admin token, the owner's open roster shows **Admin** within a refresh. The new admin sees **Members and admins are read-only here** and gets `/kick`, which refuses to target the owner. |
| `equipment` | Chest menu, looting, equipping a helmet, eating a golden apple (absorption effect), shooting an arrow |
| `lobby` | Sidebar, chat echo, `/link` graceful standalone message, play menu and mode queue, template dialog, paged and searchable server browser |
| `proxy` | Login through Velocity modern forwarding, `/join` usage from NexusProxy, `/nexus info` from NexusCore |
| `moderation` (3) | Paper `/report` category menu → `Report submitted`. A moderator's `/ban` of an admin is refused (`the target has equal or higher staff rank`) and the admin stays online. A role-less player whose permission plugin grants every staff command is refused (`a staff role is required`) and the moderator stays online. Paper shows the moderator's chat as `MOD NexusBot01 …`. The fixture grants `helper` mid-session: without a relog, that player's `/ban` is refused (`bans and permanent mutes require the moderator role`) and their chat shows `HELPER NexusBot02 …`. Chat reaches others before the mute; after `/mute`, Paper answers `You are muted` and the witness never receives the line. `/kick` disconnects and the player rejoins. `/ban` disconnects and the next login is refused with the reason. |

## Results · 2026-12-01

Java 25 on macOS, Paper `26.3-273`, Velocity `4.3.1-45`, MCProtocolLib `26.3-4`. Times are the release smoke's wall-clock seconds. They include Gradle builds and waits for the fixture lock while another agent ran UHC fixtures.

**First run (harness at `938d698`).** The run picked up harness fixes as each scenario rebuilt the client, so spectators and later scenarios already ran with click spacing.

| Scenario | Result | Seconds | Cause |
| --- | --- | ---: | --- |
| equipment | PASS | 132.0 | |
| fightclub | PASS | 68.6 | |
| hungergames | FAIL | 204.1 | Bots never left their pedestals (correction loop). Deathmatch's border then eliminated both on the same tick: `[Game] Match drawn.` |
| lobby | PASS | 46.3 | |
| meetup | FAIL | 132.8 | Spawns about 125 blocks apart, `tracked=0`. No opponent was within tracking range to steer toward. |
| moderation | SKIP | 0.2 | Control plane needed Kubernetes. Runs since the development mode. See [Moderation through the proxy](#moderation-through-the-proxy). |
| proxy | PASS | 40.7 | |
| skywars | FAIL | 43.7 | After the cage opened, the client hovered more than 4.5 blocks above the chests |
| spectators | PASS | 56.6 | |
| survival | PASS | 32.0 | |
| uhc-host | PASS | 51.1 | |
| uhc | PASS | 53.3 | With the 32-block border, without `--teleport` |

Before the fixes, the previous agent's runs and the UHC agent also saw `lobby` and `uhc-host` fail with clicks 102–114 ms after the previous one. Those clicks fell inside the menu cooldown and were silently ignored. Separately re-run after the fixes: `skywars`, `hungergames`, `meetup` and the new `survival-moderation` all passed.

**Final run (harness at `f52021a` plus the console-stop unwinding and the release smoke changes committed with this document).**

| Scenario | Result | Seconds | Evidence |
| --- | --- | ---: | --- |
| equipment | PASS | 30.7 | Chest menu, helmet equipped, `ABSORPTION` effect, arrow spawned, console `stop` exit 0 |
| fightclub | PASS | 38.3 | `Champion · NexusBot01`, 15 melee hits |
| hungergames | PASS | 68.8 | `[Game] Victory for NexusBot02!`, 51 melee hits |
| lobby | PASS | 31.1 | `/link` → `Dashboard link codes are unavailable on this server.`, queue, 28-entry browser, search |
| meetup | PASS | 56.7 | `[Game] Victory for NexusBot01!`, 13 melee hits after walking in from about 125 blocks apart |
| moderation | SKIP | 0.2 | Control plane needed Kubernetes. Runs since the development mode. |
| proxy | PASS | 23.9 | Modern forwarding, `/join` usage, `/nexus info` |
| skywars | PASS | 49.9 | Chest looting, bridging, `[SkyWars] Victory for NexusBot02!`, 38 melee hits |
| spectators (3) | PASS | 57.9 | `NexusBot03 entered spectator mode`, picker teleport, `[Nexus] Winner: NexusBot02` |
| survival-moderation (3) | PASS | 33.7 | `The owner cannot be removed or targeted. Only the owner can target an admin.` (ban and kick), `multiplayer.disconnect.banned.reason release-visitor-ban`, pardon and rejoin |
| survival | PASS | 23.4 | Role-gated `/gamerule`, PvP toggle, MOTD dialog, member added |
| uhc-host | PASS | 50.7 | Checklist → CutClean → confirm start; combat body `f4ee6de6-…` appeared and despawned on reconnect, `[Nexus] Winner: NexusBot01` |
| uhc | PASS | 67.2 | `[Nexus] Winner: NexusBot01`, 39 melee hits, no `--teleport` |
| fightclub-8 | PASS | 48.4 | `Champion · NexusBot01`, 105 melee hits |

Total 581 s. Every fixture passed the plugin lifecycle log check. All Paper, Velocity and NATS processes were stopped and the temporary directories removed.

**Release smoke after the managed survival scenario and Finding 12 (`fdaa144`).** Run serially with `E2E_BUDGET_SECONDS=5400` while another agent's k3d cluster was running in Docker.

| Scenario | Result | Seconds |
| --- | --- | ---: |
| equipment | PASS | 16.2 |
| fightclub | PASS | 24.7 |
| hungergames | PASS | 48.9 |
| lobby | PASS | 25.6 |
| meetup | PASS | 52.9 |
| moderation (3) | PASS | 50.1 |
| proxy | PASS | 16.6 |
| skywars | PASS | 39.4 |
| spectators (3) | PASS | 49.0 |
| survival-managed | PASS | 17.2 |
| survival-moderation (3) | PASS | 23.6 |
| survival | PASS | 14.1 |
| uhc-host | PASS | 44.3 |
| uhc | PASS | 46.6 |
| fightclub-8 | PASS | 41.3 |

Total 511 s. `moderation` now confirms `Issued mute for NexusBot02.` by name. Every fixture passed the plugin lifecycle log check. No Paper, Velocity, NATS or control-plane process or temporary directory was left behind.

## Moderation through the proxy

`moderation` runs against the control plane's [development mode without Kubernetes](controlplane.md#development-mode-without-kubernetes). The fixture:

1. Builds `controlplane`, `nexusctl` and `moderation-token` from `services/` into `tools/bots/build/bin/`, plus NexusCore and NexusProxy. On a machine without Go the fixture uses binaries already copied into that directory and prints their age.
2. Starts the JetStream broker, then `controlplane --kube=false --store=memory --static-catalog=deploy/helm/nexus/values.yaml --paper-moderation` on loopback with a fresh Ed25519 seed, and waits for `/readyz`.
3. Mints the credentials: a `proxy:e2e` token for Velocity, a delegated `moderator:proxy/e2e` staff token, and for Paper a `server:e2e-paper` token bound to `server_uid=dev-e2e-paper`, the moderation-only shape issued to managed Paper workloads. No MinecraftServer has that UID, which the development mode accepts.
4. Assigns profile roles with an admin token: `nexusctl players roles set NexusBot01 moderator` and `NexusBot03 admin`, by offline UUID. NexusProxy and NexusCore grant the matching [role permission bundles](roles.md), so the moderator's staff commands come from the role.
5. Starts Paper with NexusCore only (`NEXUS_SERVER_ID=e2e-paper`, `NEXUS_MODERATION_ENABLED=true`). Its workload token lets it read roles. Then it starts Velocity with NexusProxy, moderation enabled, the staff token, and `nexus-e2e-permissions`. That test-only plugin is compiled at fixture time from `tools/bots/fixtures/velocity-permissions/` against the Velocity jar. It grants `nexus.moderation.*` to the players in `E2E_STAFF_PLAYERS` (`NexusBot02`, who holds no role), standing in for a permission plugin, so the scenario can show that the control plane refuses staff actions without a role.
6. When the client prints `E2E fixture grant helper NexusBot02`, sets that role with `nexusctl` and announces `E2E fixture granted helper to NexusBot02` with the console's `say`.
7. After the scenario, it requires the development-mode warning and no `ERROR` record in `controlplane.log`, which it saves with the other logs.

The bots reach Paper through Velocity's static server list, because the chart's catalog has no MinecraftServer.

### Results · 2026-12-01

| Run | Result | Seconds | Evidence |
| --- | --- | ---: | --- |
| `moderation` (3), harness at `3d67af0` | PASS | 53.4 | `Report submitted.` · `the target has equal or higher staff rank` · `Issued mute for <uuid>` · `[Nexus] You are muted. Reason: release-smoke` with no witness copy in 3 s · `You were kicked. Reason: release-smoke`, rejoin · `You are banned. Reason: release-ban-check Duration: Permanent`, reconnect refused |
| `proxy`, regression check | PASS | 17.9 | Modern forwarding, `/join` usage, `/nexus info` with the control plane offline |
| `lobby`, regression check | PASS | 22.5 | Standalone lobby unchanged |
| `moderation` (3), network roles at `0a2be3f`/`2136def`, on a separate arm64 Mac | PASS | 138 / 45 | Moderator commands from the `moderator` role, no permission plugin · `the target has equal or higher staff rank` · role-less NexusBot02 with every `nexus.moderation.*` Velocity permission: `a staff role is required for moderation actions`, moderator stays online · `chat.type.text MOD NexusBot01 E2E staff probe` · after `fixture grant helper NexusBot02`, no relog: `bans and permanent mutes require the moderator role or higher` and `chat.type.text HELPER NexusBot02 E2E helper probe` · mute, kick and ban as before |
| `lobby`, `uhc-host`, `survival-moderation` (3), `proxy`, regression checks | PASS | 23, 46, 25, 17 | Standalone servers run without role permissions. With the control plane offline in `proxy`, NexusProxy logged one rate-limited `Could not read network roles (login)` warning. |

The control plane logged only the development-mode warning and the unset `NEXUS_S3_BUCKET` notice at WARN. Every RPC, including `SetPlayerRoles`, `TouchProfile`, `ListServers`, moderation calls and the refused rank check, completed without an `ERROR` record. All processes stopped and the temporary directory was removed. `tools/bots/release-smoke.sh` runs every built-in scenario, so it now runs `moderation` instead of reporting `SKIP`.

## Managed survival roster

`survival-managed` covers the managed world's read-only roster, which standalone worlds cannot show ([finding 9](#findings)). The fixture:

1. Builds the Go tools as for `moderation`, then starts the JetStream broker and `controlplane --kube=false --store=memory` with a temporary static catalog directory: the chart's `values.yaml` plus one MinecraftServer, `e2e-world` (Persistent, template `survival-vanilla`, owner `NexusBot01`, status `Ready` on the Paper port).
2. Waits for `GetServer` to project the catalog object, then adds `NexusBot02` as a member with `UpdateServer` and an admin token, a trusted roster caller like the lobby or the dashboard.
3. Starts Paper with NexusCore and NexusSurvival as that world: `NEXUS_SERVER_ID=e2e-world`, `NEXUS_SERVER_KIND=PERSISTENT`, the owner UUID, the control-plane URL and broker, and an unbound `server:e2e-world` token. NexusSurvival's `config.yml` sets HTTPS `dashboard-url` and `members-url` values and `refresh-seconds: 5`.
4. When the client prints `E2E fixture promote NexusBot02`, calls `UpdateServer` with `add_admin_member_uuids`, requires the response to list the admin, and announces `E2E fixture promoted NexusBot02` with the console's `say`.
5. After the scenario, it stops Paper from the console and checks the shutdown sequence, then requires the development-mode warning and no `ERROR` record in `controlplane.log`.

### Results · 2026-12-01

| Run | Result | Seconds | Evidence |
| --- | --- | ---: | --- |
| `survival-managed`, harness at `fdaa144` | PASS | 17.2 | Roster from `GetServer` lists `NexusBot02` · `Member`; owner tile **Change members and admins** → `In the lobby, open My Servers → Members & whitelist.` and the dashboard link; member `/ban` → `command.unknown.command`; `UpdateServer` (admin token) confirmed the admin, and the owner's open roster showed `Admin` 1.8 s later; admin view **Members and admins are read-only here** · `Only the owner can change them`; admin `/kick NexusBot01` → `The owner cannot be removed or targeted.` |

The control plane logged only the development-mode warning and the unset `NEXUS_S3_BUCKET` notice at WARN. It answered four `GetServer` and two `UpdateServer` calls with `ok`, and credential issuance for `e2e-world` completed. Paper shut down cleanly from the console. The fixture's catalog entry needs `spec.serverID` equal to its name, or issuance retries with `invalid MinecraftServer identity for credential issuance`.

The token is unbound because development-mode credential issuance gives the catalog object a revocation generation (1) at startup, and `controlplane token --server-uid` signs only generation 0. A bound token would be refused once issuance runs ([finding 13](#findings)). The unbound token can read its own server, which is all the roster needs. Visibility and MOTD changes from the world need the bound, world-scoped credential and are not part of this scenario.

## Findings

| # | Component | Status | Summary |
| --- | --- | --- | --- |
| 1 | tools/bots | Fixed (`f52021a`) | Menu clicks less than 160 ms apart were silently dropped by NexusCore's click cooldown (`platform/paper-core` `InventoryMenus.onClick`). This broke `lobby` (mode click 102 ms after the previous one) and `uhc-host` (scenario toggle 114 ms after the previous one). The client now spaces clicks by 300 ms. |
| 2 | tools/bots | Fixed (`f52021a`) | Navigation correction loop. A step down was sent diagonally, clipped the block being left, and Paper reset the position on every tick (`(-15.5, 70.0, 0.5)` repeated). In Hunger Games, both tributes stayed on their pedestals until deathmatch's border eliminated both on the same tick (`Match drawn`). |
| 3 | tools/bots | Fixed (`f52021a`) | SkyWars `bridge-supplies` timed out because an opened cage leaves a gravity-less client hovering out of chest reach. The client now drops to the ground and walks to the chest. |
| 4 | tools/bots | Fixed (`f52021a`) | Meetup and UHC bots could not find opponents beyond the 48-block tracking range: Meetup at about 125 blocks, and UHC at 16–98 blocks with the old 100-block border. Bots now head for the border centre, and the UHC fixture uses a 32-block border. `--teleport` remains as a fallback. |
| 5 | tools/bots | Fixed (`f52021a`) | Vanilla disconnect screens lost their arguments in plain text (`multiplayer.disconnect.banned.reason` without the reason). |
| 6 | servers/survival | Not reproduced | Console `stop` at survival shutdown was reported to raise an exception, and one run exited 143. Fresh runs: console `stop` with two players online, `stop` within a second of a settings save, SIGTERM with players online, and SIGTERM with an empty server. Every variant shut down cleanly: plugins disabled, players saved, worlds and `RegionFile I/O tasks` completed, no exception. Console stops exited 0 in 1.3–1.4 s. Status 143 is SIGTERM semantics, not an error. The JVM exits with 128+15 after running Paper's shutdown hook, and `local.py` maps its own SIGTERM to 143. An outer timeout (agent tool limit, release budget, Ctrl-C) explains the 143 run. The fixture now unwinds with console `stop` first. |
| 7 | servers/survival | Open, low risk (code review) | `ConfigWriter.close()` calls `ExecutorService.shutdown()` without `awaitTermination`. A settings write submitted just before shutdown can race JVM exit and be lost or leave a `settings-*.tmp`. A `persist()` after `onDisable` would throw `RejectedExecutionException`. Suggested fix: `shutdown()` followed by `awaitTermination(5, SECONDS)` in `onDisable`, with a warning on timeout. Not observed in runs. |
| 8 | games/uhc | Resolved | The earlier `IllegalArgumentException: Plugin (NexusUHC) cannot be disabled` from `DefaultSpectatorService.sync` during `UhcMatch.close` no longer reproduces. The `uhc`, `uhc-host` and `spectators` fixtures passed the plugin lifecycle log check. |
| 9 | servers/survival | Covered by `survival-managed` | The managed roster's read-only view (**Members and admins are read-only here** for admins, **Change members and admins** for the owner) is shown only when `api.standalone()` is false, which requires `GetServer` from a control plane. `survival-managed` seeds a Persistent MinecraftServer in the development mode's static catalog, runs Paper as that world and promotes a member through `UpdateServer`. See [Managed survival roster](#managed-survival-roster). |
| 10 | games/meetup | Note | `meetup.border-radius` is clamped to 100–150. A test fixture cannot shrink the arena, so Meetup always exercises roughly 60 blocks of walking per bot. |
| 11 | games/hungergames | Note | With `deathmatch-players` at 4 or more and two tributes, deathmatch starts as soon as grace ends. Players who stay still are eliminated by the border on the same tick, and the documented draw follows. This is expected but makes idle-bot failures look like game results. |
| 12 | proxy/velocity | Fixed (`512f499`) | Staff confirmations named the target by UUID, for example `Issued mute for 827a9d10-dcdb-3541-b7fb-fc63105384cf.`, even when the command used an online player's name. Issue and revoke confirmations now show the username (online player, network heartbeats, then stored profile) with the UUID on hover and click-to-copy, and fall back to the UUID. |
| 13 | services (controlplane) | Fixed in tooling (`controlplane token --generation`); scenario still uses the unbound token | `controlplane token --server-uid` cannot mint a token for a MinecraftServer that exists in the development mode's static catalog. Credential issuance stamps the object with token generation 1 at startup, and the command signs generation 0, so `isCurrentServerCredential` refuses it. `survival-managed` uses an unbound `server:<id>` token instead, which can read its own server but cannot call the world-scoped `UpdateServer`. Suggested fix: a `--generation` flag on `controlplane token`, or a development-mode issuance that keeps generation 0 for catalog objects. |
