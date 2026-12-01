# Ultra Hardcore

Nexus UHC runs one match per Paper 26.3 server. Public minigame instances begin a countdown when their roster meets the configured minimum. On a custom game, the server owner can open `/host` to edit the rules, select scenarios, manage admission, and start the match. Server operators default to `nexus.uhc.host` and `nexus.uhc.moderate`.

## Build and play locally

Run `./gradlew :games:uhc:build --console=plain` to build the shaded plugin and run its tests. Use `./gradlew :games:uhc:runServer` to launch Paper with NexusCore and UHC. Grant operator access from the console to a local test account to use `/host`. Lower the minimum roster and the match timers for local play. Disable pregeneration or use a small starting border and clear the intermediate schedule when iterating on gameplay.

Each match creates a new seeded overworld plus any enabled dimensions. Pregeneration covers the overworld starting border and slows down when TPS or MSPT is unhealthy. Paper registers and unloads dimensions on the server thread. Scatter searches detached chunk snapshots and places each team on safe terrain before it releases the players. The end phase evacuates players, unloads and deletes isolated match dimensions, and asks Nexus to recycle the instance.

## Rules and server settings

The keys below are YAML names in `plugins/NexusUHC/config.yml`. Prefix them with `uhc.` for Nexus server settings. The server applies `game.mode` before explicit UHC overrides. Queue modes accept `solo`, `duos`, `teams-2` through `teams-10`, and `red-vs-blue`. The effective player cap also respects Nexus capacity. Changes from the in-game editor apply to the current instance.

| Area | Setting keys |
|---|---|
| Lobby | `team-mode`, `team-size`, `min-players`, `max-players`, `countdown-seconds`, `practice`, `whitelist` |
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
| Players | `/uhc rules`, `/scenarios list`, `/scenarios explain <id>`, `/kt`, `/helpop <message>` |
| Chosen teams | `/team create`, `/team invite <player>`, `/team accept`, `/team leave` |
| Red vs Blue | `/team join red`, `/team join blue`, `/team leave` |
| Team members | `/tc [message]`, `/tl`, `/bp` when enabled |
| Late entrants and spectators | `/latescatter` during the late-join window, `/spec` to select a player |
| Hosts | `/host`, `/uhc start`, `/uhc set <key> <value>`, `/scenarios toggle <id>`, `/wl on\|off\|add\|remove\|all\|clear` |
| Staff | `/mod`, `/stafftp <player>`, `/freeze <player>`, `/alerts`, `/helpop reply <player> <message>`, `/latescatter <player>`, `/revive <player>`, `/respawn <player>` |

Whitelist entries can be Minecraft names or UUIDs. `/wl all` admits the players currently online. With a whitelist active, the server hides public matchmaking slots. Players already in contention can reconnect until their offline deadline.

Disconnect bodies drop saved gear if slain, and an on-time reconnect restores the saved inventory and remaining body health. A host revive restores the death snapshot. Use `/respawn` for a clean re-entry. If the ordinary death already dropped loot, reviving with inventory also restores the items that dropped.

Craft a golden head by surrounding a player skull with eight gold ingots. In a statless match, the result preserves the match roster and winners and sends no player-stat deltas. Kill and team displays still work during play.

## Implementation references

The legacy feature inventory was checked against the historical Noobsters UHC README and the Monad and Mundial UHC repositories. The current plugin uses Nexus and Paper interfaces for its runtime. [Noobsters UHC](https://github.com/noobstersmc/UHC-1.16), [Monad UHC](https://github.com/thejcedeno/monad-uhc), [Mundial UHC](https://github.com/InfinityZ25/mundial-uhc)
