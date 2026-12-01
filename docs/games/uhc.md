# Ultra Hardcore

Nexus UHC runs one match per Paper 26.3 server. Public minigame instances begin a countdown when their roster meets the configured minimum. The custom game owner can open `/host` to review teams, scenarios, border, timers, and the whitelist, then confirm the start. The checklist shows the current roster and why Start is unavailable when a prerequisite is missing. Server operators default to `nexus.uhc.host` and `nexus.uhc.moderate`.

## Build and play locally

Run `./gradlew :games:uhc:build --console=plain` to build the shaded plugin and run its tests. Use `./gradlew :games:uhc:runServer` to launch Paper with NexusCore and UHC. Grant operator access from the console to a local test account to use `/host`. For a one-player smoke test, set `uhc.min-players` to `1` and `uhc.pvp-seconds` to `0` in `NEXUS_SETTINGS`. Disable pregeneration, clear the intermediate schedule, and use a small starting border for faster iteration. Use `uhc start` at the console after joining, or set `uhc.auto-start` to `true` for a local automated fixture.

Each match creates a new seeded overworld plus any enabled dimensions. Pregeneration covers the overworld starting border and slows down when TPS or MSPT is unhealthy. Paper registers and unloads dimensions on the server thread. Scatter searches detached chunk snapshots and places each team on safe terrain before it releases the players. The end phase evacuates players, unloads and deletes isolated match dimensions, and asks Nexus to recycle the instance.

## Rules and server settings

The keys below are YAML names in `plugins/NexusUHC/config.yml`. Prefix them with `uhc.` for Nexus server settings. The server applies `game.mode` before explicit UHC overrides. Queue modes accept `solo`, `duos`, `teams-2` through `teams-10`, and `red-vs-blue`. The effective player cap also respects Nexus capacity. Changes from the in-game editor apply to the current instance. Managed official games default to autostart, a four-player minimum, a 30-second countdown, a 2,000-block opening border and no natural health regeneration. Custom games and standalone servers default to manual starts. The bundled YAML supplies the common values and Nexus server settings can override them.

| Area | Setting keys |
|---|---|
| Lobby | `team-mode`, `team-size`, `min-players`, `max-players`, `countdown-seconds`, `auto-start`, `practice`, `whitelist` |
| Progression | `final-heal-seconds`, `pvp-seconds`, `meetup-seconds`, `deathmatch-seconds`, `match-limit-seconds`, `end-delay-seconds` |
| Border | `border-start-size`, `border-schedule`, `border-final-size`, `border-final-shrink-seconds`, `border-damage-per-block` |
| World | `seed`, `seed-blacklist`, `pregen`, `pregen-concurrency`, `pregen-max-mspt`, `center-clear-radius`, `nether`, `nether-close-seconds`, `end` |
| Scatter | `scatter-min-distance`, `scatter-attempts`, `scatter-per-tick`, `late-join-seconds` |
| Combat | `friendly-fire`, `horses`, `potions`, `strength`, `absorption`, `natural-regeneration`, `disconnect-dq-seconds`, `combat-log-body` |
| Loot and stats | `apple-rate`, `flint-rate`, `golden-heads`, `head-on-pole`, `golden-head-hearts`, `backpacks`, `statless` |
| Moderation and scenarios | `ore-alert-count`, `ore-alert-window-seconds`, `scenarios` |

Set `team-mode` to `ffa`, `random`, `chosen`, or `red-vs-blue`. Use `team-size` for groups of two through ten in random and chosen modes. Rates are integer percentages. Match timings are seconds from the end of scatter. Set a final heal, Nether close, or deathmatch time of `-1` to disable that scheduled event. Leave `seed` empty for a random seed. Separate blocked numeric seeds and scenario IDs with commas.

Border sizes are diameters. An intermediate step uses `seconds:diameter:duration`. For example, `1800:1000:300,2400:500:300` shrinks to 1,000 blocks at 30 minutes and 500 blocks at 40 minutes. The final shrink begins at meetup. Set deathmatch at or after that shrink completes. A match that reaches its time limit with multiple sides still alive ends in a draw.

## Commands

| Audience | Commands |
|---|---|
| Players | `/uhc rules`, `/scenarios list`, `/scenarios explain <id>`, `/kt`, `/uhcstats [online player]`, `/helpop <message>` |
| Chosen teams | `/team create`, `/team invite <player>`, `/team accept`, `/team leave` |
| Red vs Blue | `/team join red`, `/team join blue`, `/team leave` |
| Team members | `/tc [message]`, `/tl`, `/bp` when enabled |
| Late entrants and spectators | `/latescatter` during the late-join window, `/spec` to select a player |
| Hosts | `/host`, `/uhc start`, `/uhc cancel`, `/uhc status`, `/uhc set <key> <value>`, `/uhc preset list\|save\|load`, `/uhc heal`, `/uhc pvp on\|off`, `/scenarios toggle <id>`, `/wl on\|off\|add\|remove\|all\|list\|clear` |
| Staff | `/mod`, `/stafftp <player>`, `/inspect <player>`, `/freeze <player>`, `/alerts`, `/helpop reply <player> <message>`, `/latescatter <player>`, `/revive <player>`, `/respawn <player>` |

The console can run host actions that do not open an inventory. Use `/uhc cancel` during countdown or world preparation to return to the lobby and pause autostart. Start manually or reapply the autostart rule to resume. A manual PvP change applies immediately. The scheduled PvP milestone still runs if pending.

Save or load a preset in the host checklist or with `/uhc preset save <name>` and `/uhc preset load <name>`. Presets include all effective rules, enabled scenarios, the whitelist toggle, and the entries. Loading applies the whole snapshot only if it passes validation against the current lobby and server capacity. Files live in `plugins/NexusUHC/presets/` and last as long as the instance's filesystem. Provision recurring events with Nexus template settings.

Whitelist entries can be Minecraft names or UUIDs. `/wl all` admits the players currently online. With a whitelist active, the server hides public matchmaking slots. Players already in contention can reconnect until their offline deadline.

An on-time reconnect restores the saved inventory and remaining body health. Slain combat bodies and ordinary player deaths send the same loot event with the victim, credited killer, location, and remaining items. Scenario rewards and the defeated team’s backpack can go into a Timebomb chest. NoClean protection follows the player UUID across disconnects. Expired disconnects use the disqualification drop path. A host revive restores the death snapshot. Use `/respawn` for a clean re-entry. If the ordinary death already dropped loot, reviving with inventory also restores the items that dropped.

Craft a golden head by surrounding a player skull with eight gold ingots. In a statless match, the result preserves the match roster and winners and sends no player-stat deltas. Kill and team displays still work during play.

## Legacy parity checklist

Compared source at `1b75c48` (Noobsters), `b14bf68` (Monad), and `e7f0704` (Mundial). The DeepWiki endpoint returned HTTP 429 during the review. The checklist uses the repositories' source for feature evidence. [Noobsters UHC](https://github.com/noobstersmc/UHC-1.16/tree/1b75c48), [Monad UHC](https://github.com/thejcedeno/monad-uhc/tree/b14bf68), [Mundial UHC](https://github.com/InfinityZ25/mundial-uhc/tree/e7f0704)

| Feature | Nexus status | Legacy reference |
|---|---|---|
| Launch, readiness, rule editing, autostart and live status | Implemented. Checklist with confirmation, cancellable countdown/preparation, named presets, console controls. | Noobsters `StartCommand`, `ConfigCommand`, `UHCCommand`, `ConfigGui`. |
| World creation, optional dimensions, scatter, border and timed stages | Implemented. Seed controls, tick-paced preparation, safe team scatter, shrinking border, Nether closure and deathmatch. | Noobsters `WorldCMD`, `GameLoopCMD`; Mundial `GameManagementCommands`. |
| Game recovery after player departure or death | Implemented for reconnect and staff restoration within a running match. Full match restoration after a server crash is absent. | Noobsters `LatescatterCMD`, `GameRestoreCMD`, `UHCCommand`. |
| Teams and shared storage | Implemented for solo, random, chosen and red-vs-blue. Chosen mode has invitations and team chat. The last elimination releases the backpack. Staff force-join and leader transfer are absent. | Noobsters `TeamCMD`, `BackPack`; Monad `TeamCommands`, `SudoTeamCommands`, `BackPacks`. |
| Staff tools and admission | Implemented for whitelist, moderator spectators, teleport, freeze, ore alerts, helpop, inventory viewing, manual heal/PvP, late scatter and revival. Serialized inventory imports and proximity/guest staff tools are absent. | Noobsters `Whitelist`, `ToolCMD`, `InventoriesCMD`, `HelpopCommand`, `PVP`. |
| Lobby, scatter and match scoreboards | Implemented. Roster, mode and scenario count before start, preparation and scatter progress on the boss bar, then clock, milestones, survivors, kills, PvP and border. Tab and nametags show team color and health. | Noobsters `LobbyScoreboard`, `ScatterScoreboard`, `IngameScoreboard`; Mundial board prototype. |
| Stats | Implemented. Nexus match results record winners, kills, deaths, assists, damage, ore and healing-item counters. `/kt` shows match kills and `/uhcstats` reads recorded player totals. Statless games omit aggregate deltas. Results use a stable ID, retry until acknowledged, and wait up to `game.result-flush-seconds` (default 30) before recycling. | Noobsters `StatsListener`, `UHCCommand`. |
| Configurable materials and restrictions | Implemented for natural regeneration, absorption, heads, horses, potions, strength, apple/flint rates and scenario options. Bed and trident switches, potion-tier limits, item burning and trading switches are absent. | Noobsters `ConfigCommand`. |
| Enabled scenarios and death loot | 46 built-in scenarios. Common legacy rules include CutClean, Limitations, NoClean, NineSlots, Timber, GoneFishing, and Timebomb. Legacy specialty modes such as Moles, UHCRun and Vengeful Spirits are absent. | Noobsters `gamemodes`; Monad `scenarios/impl`. |
| Match infrastructure | Nexus owns routing, reporting and recycling through platform APIs. The old Condor, MongoDB and Redis integration is absent. | Noobsters `condor` and README. |
