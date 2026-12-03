# Ultra Hardcore

Nexus UHC runs one match per Paper 26.3 server. Public minigame instances begin a countdown when their roster meets the configured minimum. The custom game owner can open `/host` to review teams, scenarios, border, timers, and the whitelist, then confirm the start. The checklist shows the current roster and why Start is unavailable when a prerequisite is missing. Server operators default to `nexus.uhc.host` and `nexus.uhc.moderate`.

## Build and play locally

Run `./gradlew :games:uhc:build --console=plain` to build the shaded plugin and run its tests. Use `./gradlew :games:uhc:runServer` to launch Paper with NexusCore and UHC. Grant operator access from the console to a local test account to use `/host`. For a one-player smoke test, set `uhc.min-players` to `1` and `uhc.pvp-seconds` to `0` in `NEXUS_SETTINGS`. Disable pregeneration, clear the intermediate schedule, and use a small starting border for faster iteration. Use `uhc start` at the console after joining, or set `uhc.auto-start` to `true` for a local automated fixture.

Each match creates a new seeded overworld plus any enabled dimensions. Pregeneration covers the overworld starting border and slows down when TPS or MSPT is unhealthy. Paper registers and unloads dimensions on the server thread. Scatter searches detached chunk snapshots and places each team on safe terrain before it releases the players. The end phase evacuates players, unloads and deletes isolated match dimensions, and asks Nexus to recycle the instance.

## Rules and server settings

Every rule below is a YAML key in `plugins/NexusUHC/config.yml`. Prefix it with `uhc.` to set it as a Nexus server setting, for example `uhc.pvp-seconds=900`. The server applies the bundled YAML, then `game.mode`, then explicit `uhc.*` overrides. An invalid value logs a warning and keeps the previous one. Hosts change the same keys with `/uhc set <key> <value>` or the `/host` editor while the lobby is open. The Default column is the bundled value.

Queue modes accept `solo`, `modern`, `duos`, `teams-2` through `teams-10`, and `red-vs-blue`. The effective player cap also respects Nexus capacity. Managed official minigames default `auto-start` to `true`. Custom games and standalone servers start manually. Match timings count seconds from the end of scatter. Border sizes are diameters. Rates are integer percentages.

### Lobby and teams

| Key | Default | Values | Effect |
|---|---|---|---|
| `team-mode` | `ffa` | `ffa`, `random`, `chosen`, `red-vs-blue` | How teams form. Chosen teams use invitations. Random teams fill at scatter. |
| `team-size` | `2` | 2–10 | Members per team in random and chosen modes. |
| `max-players` | `100` | 2–300 | Contender cap. The instance capacity from Nexus also applies. |
| `min-players` | `4` | 1–300 | Roster needed to start and to keep a countdown running. |
| `countdown-seconds` | `30` | 0–600 | Lobby countdown before world preparation. |
| `auto-start` | `false` | `true`, `false` | Starts the countdown when the roster reaches `min-players`. Defaults to `true` on managed official minigames. |
| `friendly-fire` | `false` | `true`, `false` | Lets teammates damage each other. |
| `practice` | `false` | `true`, `false` | Lobby PvP with an iron sword and food. |
| `whitelist` | `false` | `true`, `false` | Whitelist state at boot. `/wl` changes it at runtime. |
| `backpacks` | `false` | `true`, `false` | Shared `/bp` storage for teams of two or more. |

### Modern scenarios

The `modern` fleet and **Custom UHC** mode enable Wind Walker, Trial Run, and Crafter’s Ban. The same selection is bundled as the `modern` host preset. Hosts can choose the scenarios individually in the scenario menu or save their own combination.

| Scenario | Rule |
| --- | --- |
| Wind Walker (`windwalker`) | Ender pearls turn into an equal number of wind charges. |
| Trial Run (`trialrun`) | A copper marker near center marks a seed-positioned chamber with a breeze trial spawner and a trial-key vault. Choose before starting the countdown. |
| Crafter’s Ban (`craftersban`) | Personal grids and crafting tables are disabled. Contenders start with a crafter and stone buttons. Choose before starting the countdown. |

In official team queues, parties that fit the selected team size are kept together when the roster locks.

### Timeline

| Key | Default | Values | Effect |
|---|---|---|---|
| `final-heal-seconds` | `600` | -1–86400 | Heals every contender once. `-1` disables it. |
| `pvp-seconds` | `1200` | 0–86400 | End of the grace period. |
| `meetup-seconds` | `3000` | 0–86400 | Meetup announcement and start of the final shrink. Must be at or after PvP. |
| `deathmatch-seconds` | `-1` | -1–86400 | Moves contenders to a ring at the center and closes the Nether. `-1` disables it. Must be at or after the final shrink ends. |
| `match-limit-seconds` | `4500` | 1–172800 | Ends the match. Several sides still alive make a draw. |
| `nether-close-seconds` | `2400` | -1–86400 | Closes Nether portals and returns players inside to the center. `-1` keeps it open. |
| `late-join-seconds` | `600` | 0–86400 | How long `/latescatter` admits first-time entrants. |
| `disconnect-dq-seconds` | `300` | 1–7200 | Offline time before a contender is disqualified. |
| `end-delay-seconds` | `20` | 1–300 | Time on the result screen before worlds unload and the server recycles. |

### Border and world

| Key | Default | Values | Effect |
|---|---|---|---|
| `border-start-size` | `2000` | 32–6000 | Opening border. Pregeneration covers this square. It must be wider than twice `center-clear-radius` plus 4. |
| `border-schedule` | `1800:1000:300,2400:500:300` | `seconds:diameter:duration`, comma-separated | Intermediate shrinks. Each must start after the previous one ends, shrink, and finish before meetup. Blank disables them. |
| `border-final-size` | `100` | 10–6000 | Diameter after the final shrink. |
| `border-final-shrink-seconds` | `90` | 0–14400 | Duration of the final shrink, which begins at meetup. |
| `border-damage-per-block` | `1` | 0–40 | Damage per second for each block outside the border. |
| `center-clear-radius` | `10` | 0–64 | Flattened square around 0, 0. Deathmatch places contenders on a ring of up to this radius. |
| `seed` | blank | signed 64-bit integer | Fixed world seed. Blank picks a random one. |
| `seed-blacklist` | blank | comma-separated integers | Seeds that a random pick or a host may not use. |
| `nether` | `true` | `true`, `false` | Creates a match Nether with a border one eighth of the overworld's. |
| `end` | `false` | `true`, `false` | Creates a match End. |
| `pregen` | `true` | `true`, `false` | Generates every chunk inside the opening border before scatter. |
| `pregen-concurrency` | `12` | 1–32 | Chunk requests in flight, and the most admitted per tick. |
| `pregen-max-mspt` | `45` | 10–150 | Pregeneration pauses at this average tick time or below 17 TPS, and runs at a quarter rate from 80% of it. Scatter teleports use the same limit. |

### Scatter

| Key | Default | Values | Effect |
|---|---|---|---|
| `scatter-min-distance` | `75` | 1–1000 | Blocks between teams at the initial scatter. |
| `scatter-attempts` | `128` | 16–512 | Terrain samples per team before scatter fails. |
| `scatter-per-tick` | `4` | 1–32 | Teleports started per tick, with four times as many in flight. Halves from 80% of `pregen-max-mspt` and drops to one above it. |

### Combat and items

| Key | Default | Values | Effect |
|---|---|---|---|
| `natural-regeneration` | `false` | `true`, `false` | Health regeneration from food. |
| `absorption` | `false` | `true`, `false` | Absorption hearts from golden apples and heads. |
| `strength` | `false` | `true`, `false` | The Strength effect from any source. |
| `potions` | `true` | `true`, `false` | Brewing, drinking and throwing potions. |
| `potion-max-tier` | `5` | 1–5 | Highest potion level allowed. `1` permits level I only. |
| `horses` | `false` | `true`, `false` | Riding horses and their relatives. |
| `beds` | `true` | `true`, `false` | Using beds, which also stops bed explosions in the Nether. |
| `tridents` | `true` | `true`, `false` | Throwing and striking with tridents. |
| `villager-trading` | `true` | `true`, `false` | Opening a villager's trades. |
| `item-burning` | `true` | `true`, `false` | Fire and lava destroy dropped items. `false` protects death loot. |
| `apple-rate` | `2` | 0–100 | Apple chance per broken leaf. Shears and Silk Touch never drop one. |
| `flint-rate` | `40` | 0–100 | Flint chance per broken gravel. |
| `golden-heads` | `true` | `true`, `false` | Players drop their head. A head ringed by eight gold ingots crafts a golden head. |
| `head-on-pole` | `false` | `true`, `false` | Places the head on a fence post where there is room, instead of dropping it. |
| `golden-head-hearts` | `4` | 1–20 | Hearts restored by a golden head. |
| `combat-log-body` | `true` | `true`, `false` | A disconnected contender leaves an attackable body with their gear. |

### Events, staff and recovery

| Key | Default | Values | Effect |
|---|---|---|---|
| `scenarios` | blank | comma-separated IDs | Scenarios enabled at boot. See `/scenarios list`. |
| `statless` | `false` | `true`, `false` | Reports the roster and winners without player stat changes. |
| `announcement-titles` | `true` | `true`, `false` | Titles and sounds for the countdown, the start, milestones and the result. |
| `milestone-warning-seconds` | `300,60,30,10,5,4,3,2,1` | comma-separated, 1–3600, up to 24 | Lead times for chat warnings before each milestone. Blank disables them. |
| `ore-alert-count` | `12` | 1–64 | Diamond ores mined inside the window that raise a staff alert. |
| `ore-alert-window-seconds` | `90` | 1–1800 | Window for `ore-alert-count`. |
| `staff-near-radius` | `100` | 8–512 | Search radius for `/staffnear`. |
| `checkpoint-seconds` | `30` | 5–300 | Interval between recovery checkpoints. |
| `resume-attempts` | `3` | 0–10 | Consecutive failed recoveries allowed before the saved match is set aside. `0` turns checkpoints and resume off. |
| `slow-tick-log-millis` | `50` | 0–1000 | Logs a warning, at most every ten seconds, when UHC's own tick takes this long from scatter onward. `0` disables it. |

### Settings read only from config.yml

Two sections have no `uhc.*` server-setting form. Edit them in `plugins/NexusUHC/config.yml` or ship them in the template.

`announcements.sounds.<cue>` sets `key`, `volume` (0–4) and `pitch` (0.5–2) for the cues `countdown`, `start`, `warning`, `milestone` and `result`. A blank key silences that cue. A config file saved by an older build inherits the bundled cues.

| Cue | Default sound | Volume | Pitch |
|---|---|---|---|
| `countdown` | `minecraft:block.note_block.hat` | 1.0 | 1.0 |
| `start` | `minecraft:entity.ender_dragon.growl` | 0.6 | 1.0 |
| `warning` | `minecraft:block.note_block.pling` | 1.0 | 1.0 |
| `milestone` | `minecraft:entity.wither.spawn` | 0.5 | 1.2 |
| `result` | `minecraft:ui.toast.challenge_complete` | 1.0 | 1.0 |

`scenario-options.<id>.<option>` overrides one scenario option, for example `scenario-options.timebomb.seconds: 45`. Values outside the range are clamped. A scenario reads its options each time it is enabled.

## Scenarios

There are 49 built-in scenarios. `/scenarios` opens the menu, and hosts toggle them there or with `/scenarios toggle <id>`. Scenarios without options are Absorptionless, Backpacks, CatEyes, Horseless, NoFall, Rodless, Switcheroo, ThunderKill and Unbreakable.

| Scenario ID | Options (default, range) |
|---|---|
| `barebones` | `diamonds` 1, `string` 2, `arrows` 16, `block-anvil-enchants` true, `head-name` |
| `bestpve` | `interval-seconds` 600 (1–7200), `health-per-interval` 2 (1–20), `max-extra-health` 40 (2–200) |
| `bleedingsweets` | `diamonds` 1, `gold` 5, `books` 1, `string` 2, `arrows` 16 |
| `blooddiamonds`, `bloodgold` | `health-cost` 1 (0–20) |
| `bomberman` | `fuse-seconds` 4 (1–60), `power` 4 (0.5–10) |
| `bowless` | `include-crossbows` true |
| `cutclean` | `cook-food` true |
| `diamondless`, `goldless`, `ironless` | `keep-xp` false |
| `doublehealth` | `extra-health` 20 (1–100) |
| `doubleores`, `tripleores` | `multiplier` 2 or 3 (1–8) |
| `enchantless` | `block-anvil-enchants` true |
| `fireless` | `extinguish` true |
| `goldenfleece` | `chance` 0.25 (0–1) |
| `goldenretriever` | `head-name` |
| `gonefishing` | `enchant-level` 3 (1–3) |
| `hasteybabies` | `efficiency` 1 (1–5), `unbreaking` 1 (1–3) |
| `hasteyboys` | `efficiency` 3 (1–5), `unbreaking` 3 (1–3) |
| `infiniteenchanter` | `books` 32 (1–64), `bookshelves` 32 (1–64), `minimum-level` 100 (1–1000) |
| `kings` | `extra-health` 20 (1–100), `poison-seconds` 15 (1–180), `weakness-seconds` 180 (1–600) |
| `limitations` | `diamond` 16, `gold` 32, `iron` 64 |
| `luckyleaves` | `apple-chance` 0.005 (0–1) |
| `moles` | `kit-golden-apples` 1 (1–16), `kit-arrows` 16 (1–64), `kit-food` 8 (1–64) |
| `nineslots` | `slot-name` |
| `noclean` | `seconds` 20 (1–300) |
| `rewardinglongshots` | `iron-distance` 30, `gold-distance` 50, `diamond-distance` 100 (1–512), `jackpot-distance` 200 (1–1024) |
| `skyhigh` | `start-seconds` 1800 (0–14400), `interval-seconds` 10 (1–300), `minimum-y` 150 (-64–320), `damage` 2 (0.5–40) |
| `soup` | `mushroom-heal` 4 (1–20), `rabbit-heal` 8 (1–20) |
| `superheroes` | `level` 1 (1–3) |
| `timber` | `require-axe` true, `max-blocks` 64 (1–128), `leaf-limit` 96 (0–256), `leaf-delay-ticks` 12 (8–100) |
| `timebomb` | `seconds` 30 (1–300), `power` 4 (0.5–10), `damage-blocks` true, `countdown-prefix` |
| `uhcrun` | `timer-percent` 50 (10–100), `nether` false, `random-tick-speed` 12 (3–60), `speed-level` 1 (1–3), `books-per-craft` 3 (1–16), `ore-extra-xp` 3 (0–20), `smelt-ticks` 40 (1–200) |
| `vanillaplus` | `apple-chance` 0.03 (0–1), `flint-chance` 0.3 (0–1) |
| `veinminer` | `max-blocks` 32 (1–128) |
| `vengefulspirits` | `blaze-below-y` 50 (-64–319), `ghast-height-offset` 20 (0–40) |
| `webcage` | `radius` 1 (1–3) |
| `xphunter` | `multiplier` 2 (1–10) |

Every scenario also accepts `description`, a MiniMessage line shown in the menu.

### Specialty modes

**Moles** needs teams of two or more, and the host checklist blocks the start otherwise. At the start one member of each team with at least two players becomes a mole. Moles are grouped into hidden factions of up to `team-size` players. A mole wins with its faction and no longer with its public team. Tab colors, team chat, `/tl` and backpacks keep showing the public team. Moles use `/mole` to list allies, `/mole kit` once for supplies, and `/mc <message>` for faction chat. Team damage is on for everyone once factions exist, whatever `friendly-fire` says. Only members of the same faction are protected from each other. Otherwise a team could find its mole by checking whose hits land. The sidebar counts public sides only.

**UHC Run** is a pack. Enabling `uhcrun` also enables CutClean, HasteyBoys, Timber and LuckyLeaves. The host cannot toggle those individually while the pack is on, and `/scenarios list` shows the pack as one entry. When the countdown ends, the pack multiplies final heal, PvP, meetup, deathmatch, Nether close, late join, the match limit and every border step by `timer-percent`. The lobby and saved presets keep the unscaled rules. With the default 50%, the bundled schedule becomes PvP at 10:00, meetup at 25:00 and a 37:30 limit. The Nether is off unless the pack's `nether` option and the `nether` rule are both true. Players get Speed and Night Vision. Wooden tools other than swords craft as stone, one book recipe yields `books-per-craft`, ores drop extra XP, and furnaces finish in `smelt-ticks`.

**Vengeful Spirits** spawns a blaze where a contender or combat body dies below `blaze-below-y`, and a ghast `ghast-height-offset` blocks above a higher death.

Moles and UHC Run must be chosen in the lobby. Other scenarios can be toggled until the match ends.

## Announcements

A boss bar tracks the lobby roster, the countdown, preparation and scatter progress, then the time to the next milestone. Chat announces each milestone as it happens. Ahead of each one, chat warnings fire at the lead times in `milestone-warning-seconds`. Milestones close together each get their own warnings. The final shrink starts with meetup and shares its warnings and title. With `announcement-titles` on, players also get a title for the last five countdown seconds, the end of scatter, each milestone and the result, each with its sound cue. Turning titles off keeps the chat lines and the boss bar.

## Commands

| Audience | Commands |
|---|---|
| Players | `/uhc rules`, `/scenarios`, `/scenarios list`, `/scenarios explain <id>`, `/kt`, `/uhcstats [player or UUID]`, `/uhcstats match [player]`, `/helpop <message>` |
| Chosen teams | `/team create`, `/team invite <player>`, `/team accept`, `/team leader <teammate>`, `/team leave`, `/team list` |
| Red vs Blue | `/team join red`, `/team join blue`, `/team leave` |
| Team members | `/tc [message]`, `/tl`, `/bp` when enabled |
| Moles | `/mole`, `/mole kit`, `/mc <message>` |
| Late entrants and spectators | `/latescatter` during the late-join window, `/spec` for the player picker, `/spec <player>` to follow one, `/spec stop` to fly free |
| Hosts | `/host`, `/uhc start`, `/uhc cancel`, `/uhc status`, `/uhc set <key> <value>`, `/uhc preset list\|save\|load`, `/uhc heal`, `/uhc pvp on\|off`, `/uhc guest add\|remove <player>`, `/uhc forceteam <player> <team id\|new\|leave>`, `/uhc inventory export\|import <player> <name>`, `/uhc debug`, `/uhc debug reset`, `/scenarios toggle <id>`, `/wl on\|off\|add\|remove\|all\|list\|clear` |
| Staff | `/mod`, `/stafftp <player>`, `/staffnear [player]`, `/inspect <player>`, `/freeze <player>`, `/alerts`, `/helpop reply <player> <message>`, `/latescatter <player>`, `/revive <player>`, `/respawn <player>` |

Server operators default to `nexus.uhc.host` and `nexus.uhc.moderate`. The owner of a custom game is a host. The console can run host actions that do not open an inventory. Use `/uhc cancel` during countdown or world preparation to return to the lobby and pause autostart. Start manually or reapply the autostart rule to resume. A manual PvP change applies immediately. The scheduled PvP milestone still runs if pending.

Only the leader of a chosen team can invite. `/team leader` hands leadership to a teammate. `/uhc forceteam` works in the lobby and countdown for every team mode except solo. Team IDs come from `/team list`. `new` creates a team for the player, which also lets a host seed random teams before the start.

`/uhc guest add` gives one player staff commands for this match without a permission. The guest enters moderation spectating, passes the whitelist, and stays a spectator while a guest. A contender cannot become a guest after scatter. Staff freezes and guests survive a restart.

`/uhc inventory export` writes a living contender's 41 inventory slots to `plugins/NexusUHC/inventories/<name>.inv`. `import` replaces a contender's inventory from that file. Use it to hand out a prepared kit or to return items after a ruling.

The `/spec` picker lists living contenders by team. Left-click a head to teleport beside that player and right-click to follow their view. Paper cancels inventory clicks from players in spectator mode before plugins see them. The picker and the shared Nexus menus (`/host`, the `/scenarios` toggles and rule pages) handle those clicks anyway, so they work while a host or moderator is spectating.

`/staffnear` lists up to 20 contenders within `staff-near-radius` blocks of the moderator or of the named player, nearest first.

Save or load a preset in the host checklist or with `/uhc preset save <name>` and `/uhc preset load <name>`. Presets include all effective rules, enabled scenarios, the whitelist toggle, and the entries. Loading applies the whole snapshot only if it passes validation against the current lobby and server capacity. Files live in `plugins/NexusUHC/presets/` and last as long as the instance's filesystem. Provision recurring events with Nexus template settings.

Whitelist entries can be Minecraft names or UUIDs. `/wl all` admits the players currently online. With a whitelist active, the server hides public matchmaking slots. Players already in contention can reconnect until their offline deadline. Staff and guests bypass the whitelist.

An on-time reconnect restores the saved inventory and remaining body health. Slain combat bodies and ordinary player deaths send the same loot event with the victim, credited killer, location, and remaining items. On a combat-body death, NexusCosmetics can play the offline victim’s cached death effect and the online killer’s equipped kill effect at the body’s location. Scenario rewards and the defeated team’s backpack can go into a Timebomb chest. NoClean protection follows the player UUID across disconnects. Expired disconnects use the disqualification drop path. A host revive restores the death snapshot. Use `/respawn` for a clean re-entry. If the ordinary death already dropped loot, reviving with inventory also restores the items that dropped.

## Stats

Aborted matches and one-player practice runs finish locally without publishing a result. A completed multiplayer match carries these per-player deltas unless `statless` is on: `wins`, `kills`, `deaths`, `assists`, `damage_dealt`, `damage_taken`, `matches_played`, `seconds_played`, `diamonds`, `gold`, `gapples_eaten`, `enchanted_gapples_eaten`, `heads_eaten`, `projectile_shots`, `projectile_hits`, `hostile_mob_kills` and `passive_mob_kills`. Ore counters skip blocks a player placed. Play time counts from the end of scatter, or from a late entry, until elimination, and keeps running through a disconnect grace period. `/uhcstats` reads recorded totals from Nexus. `/uhcstats match` shows the live match for any contender and works in statless games. `/kt` lists the top ten killers.

## Crash and restart recovery

While a match is in play, UHC writes `plugins/NexusUHC/match-checkpoint.json` every `checkpoint-seconds`, within five seconds of a death, disconnect, late entry, revive, scenario toggle or staff change, and on a clean shutdown. The file holds the stage, clock, rules, whitelist, border, rosters, teams, stats, inventories, combat bodies, death snapshots, backpacks, scenario state, guests and freezes. It is written to a temporary file, flushed, then renamed, so a crash leaves the previous checkpoint intact.

On boot, a checkpoint resumes the match in its own worlds. Every contender who was online starts in disconnect grace with a full `disconnect-dq-seconds` window, and a returning player gets the saved inventory, health and position. The clock, the border shrink and scheduled milestones continue from the checkpoint. Players see `Match recovered at <time>` when they join.

Recovery has three guards.

1. A checkpoint that cannot be parsed is renamed to `match-checkpoint.failed-<date>-<time>.json` and the lobby opens.
2. Each recovery attempt is counted in `match-checkpoint.attempts`, and the count clears when the resumed match writes its next checkpoint. After `resume-attempts` consecutive boots that never got that far, the checkpoint is set aside the same way and the lobby opens. This stops a crash loop caused by the saved match itself.
3. If recovery fails after it began loading worlds, the checkpoint is set aside and the server shuts down (standalone) or asks Nexus to recycle it (managed). The next boot opens a lobby.

A match that is set aside keeps its worlds on disk, and the log names both the renamed file and the world directories. To retry by hand, stop the server, rename the file back to `match-checkpoint.json` and start it.

`plugins/NexusUHC/match-worlds.txt` lists every match world UHC created. On boot, listed worlds that no resumed match owns are deleted. This covers a crash during preparation or scatter, before the first checkpoint exists.

Known limits. A checkpoint is local to the instance's filesystem, so a managed pod that is replaced, and not restarted in place, starts a new lobby. Paper saves chunks on its own autosave schedule, so after a hard crash terrain can be older than the inventories in the checkpoint. A match result that was accepted but not yet acknowledged when the process died is covered in [ARCHITECTURE.md](../../ARCHITECTURE.md), under matchmaking and results.

## Performance and diagnostics

UHC paces its own heavy work for a 100-player match.

- Pregeneration keeps at most `pregen-concurrency` chunk requests in flight and backs off by MSPT and TPS.
- Scatter plans one team's terrain search at a time off the main thread, then starts `scatter-per-tick` teleports per tick. Late scatters, reconnects and deathmatch moves share the same budget. All of them slow down near `pregen-max-mspt`.
- Rules are parsed once per change. Combat, block and movement handlers read cached values.
- The sidebar renders lines shared by a locale once per second, whatever the viewer count. Tab health and nametags are sampled once per second and only changed entries are sent.
- The match clock, disconnect deadlines, milestone warnings and the winner check run once per second.
- Checkpoints capture inventories on the server thread and write on a separate thread. Changes within five seconds share one checkpoint.

`/uhc debug` reports the stage, TPS, MSPT and UHC's own tick time as mean and max over the last 1,200 ticks. A second line gives mean and max milliseconds over recent samples for arrivals, the once-per-second step, the HUD update and checkpoint capture, with the last checkpoint write. A third line counts combat bodies, chunk requests with the current admission rate per tick, scatter requests, queued arrivals, enabled scenarios and players. A rate of 0 means pregeneration is paused for server health. `/uhc debug reset` starts a new measurement window, for example just before meetup. `slow-tick-log-millis` adds a log line when a single UHC tick is slow.

## Legacy parity checklist

Compared source at `1b75c48` (Noobsters), `b14bf68` (Monad), and `e7f0704` (Mundial). The DeepWiki endpoint returned HTTP 429 during the review. The checklist uses the repositories' source for feature evidence. [Noobsters UHC](https://github.com/noobstersmc/UHC-1.16/tree/1b75c48), [Monad UHC](https://github.com/thejcedeno/monad-uhc/tree/b14bf68), [Mundial UHC](https://github.com/InfinityZ25/mundial-uhc/tree/e7f0704)

| Feature | Nexus status | Legacy reference |
|---|---|---|
| Launch, readiness, rule editing, autostart and live status | Implemented. Checklist with confirmation, cancellable countdown/preparation, named presets, console controls and `/uhc debug` timings. | Noobsters `StartCommand`, `ConfigCommand`, `UHCCommand`, `ConfigGui`. |
| World creation, optional dimensions, scatter, border and timed stages | Implemented. Seed controls, tick-paced preparation, safe team scatter, shrinking border, Nether closure and deathmatch. Milestones have chat warnings at configurable lead times, titles and sounds. | Noobsters `WorldCMD`, `GameLoopCMD`; Mundial `GameManagementCommands`. |
| Game recovery after player departure, death or a server crash | Implemented. Reconnect within the offline window, late scatter, revive and respawn. Periodic checkpoints resume a match in its own worlds after a crash or restart, with bounded retries, quarantine of unusable checkpoints and cleanup of orphaned worlds. Resume is limited to the instance's own filesystem. | Noobsters `LatescatterCMD`, `GameRestoreCMD`, `UHCCommand`. |
| Teams and shared storage | Implemented for solo, random, chosen and red-vs-blue. Invitations, team chat, leader transfer and host force-join. The last elimination releases the backpack. | Noobsters `TeamCMD`, `BackPack`; Monad `TeamCommands`, `SudoTeamCommands`, `BackPacks`. |
| Staff tools and admission | Implemented. Whitelist, moderator spectators, guest staff, teleport, proximity search, freeze, ore alerts, helpop, inventory viewing, inventory export and import, manual heal/PvP, late scatter and revival. Spectators get a player menu, a follow camera and their own chat. | Noobsters `Whitelist`, `ToolCMD`, `InventoriesCMD`, `HelpopCommand`, `PVP`. |
| Lobby, scatter and match scoreboards | Implemented. Roster, mode and scenario count before start, preparation and scatter progress on the boss bar, then clock, milestones, survivors, kills, PvP and border. Tab and nametags show team color and health. | Noobsters `LobbyScoreboard`, `ScatterScoreboard`, `IngameScoreboard`; Mundial board prototype. |
| Stats | Implemented. Results record winners, kills, deaths, assists, damage, play time, ores, healing items, projectile accuracy and mob kills. `/kt` shows match kills, `/uhcstats` reads recorded totals and `/uhcstats match` shows the live match. Statless games omit aggregate deltas. Results use a stable ID, retry until acknowledged, and wait up to `game.result-flush-seconds` (default 30) before recycling. | Noobsters `StatsListener`, `UHCCommand`. |
| Configurable materials and restrictions | Implemented. Natural regeneration, absorption, heads, horses, beds, tridents, villager trading, item burning, potions with a tier cap, strength, apple/flint rates and scenario options. | Noobsters `ConfigCommand`. |
| Enabled scenarios and death loot | Implemented. 49 built-in scenarios. Common legacy rules include CutClean, Limitations, NoClean, NineSlots, Timber, GoneFishing, and Timebomb. The specialty modes Moles, UHC Run and Vengeful Spirits are included. | Noobsters `gamemodes`; Monad `scenarios/impl`. |
| Match infrastructure | Replaced. Nexus owns routing, reporting and recycling through platform APIs. The old Condor, MongoDB and Redis integration is not ported. | Noobsters `condor` and README. |

## Stats

| Key | Delta |
| --- | --- |
| `games_played` | One for each entrant when a started match finishes, including a draw. |
| `wins` | One for each member of the winning side. |
| `losses` | One for each entrant outside the winning side in a decided match. |
| `kills` | Eliminations credited to the most recent eligible attacker. |
| `deaths` | Entrant eliminations, including forfeits. |
| `assists` | Eliminations credited to other recent eligible attackers. |
| `damage_dealt` | Whole Minecraft health points dealt in eligible combat. |
| `matches_played` | Legacy alias for games_played. |
| `damage_taken` | Whole Minecraft health points taken in eligible combat. |
| `seconds_played` | Whole seconds spent on the active roster. |
| `projectile_shots` | Bow and crossbow shots and thrown tridents. |
| `projectile_hits` | Eligible arrow or trident hits on an opponent. |
| `hostile_mob_kills` | Hostile mobs killed by the entrant. |
| `passive_mob_kills` | Non-hostile mobs killed by the entrant. |
| `diamonds_mined` | Naturally generated diamond ore blocks mined. |
| `diamonds` | Legacy alias for diamonds_mined. |
| `gold` | Naturally generated gold ore blocks mined, including Nether gold. |
| `golden_apples_eaten` | Golden and enchanted golden apples consumed. |
| `gapples_eaten` | Legacy alias for golden_apples_eaten. |
| `enchanted_gapples_eaten` | Enchanted golden apples consumed. |
| `heads_eaten` | UHC golden heads consumed. |
| `scenario_wins` | One for a win with any scenario enabled at match end. |

The `statless` option suppresses deltas for the match.
