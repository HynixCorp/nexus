# The Bridge

Two teams race across a narrow lane to dive into the enemy goal. Reach five goals to win. Your side returns to its cage after each goal while the arena clears player-placed blocks. You respawn with a fresh kit when you die or fall into the void.

## Queues and private games

| Team size | Casual queue | Ranked queue |
| --- | --- | --- |
| 1v1 | `solo` | `solo-ranked` |
| 2v2 | `doubles` | `doubles-ranked` |
| 4v4 | `fours` | `fours-ranked` |

The stock chart rotates mutators in casual queues and pins Classic Bridge in ranked queues. Ranked capacity starts on demand.

Official queues start with a full roster by default. Use `/team` to form a group before the match. Bridge balances two sides and preserves as many premade teammate pairs as the roster allows. Friendly fire is disabled. Late arrivals spectate with `/spec`. A disconnect reserves your team slot for 20 seconds. A whole side forfeits when its last reservation expires.

**Custom The Bridge** is a Plus template. Choose the team size, goals to win, mutator and visibility in the creation form. Select **Private** and add members to restrict admission. The owner or a player with `nexus.bridge.host` can use `/bridge host start` and `/bridge host cancel`. Custom games wait for the host and can start with two or more players, balanced within the selected team size.

## Goals, kit and overtime

- The mid platform and lane connect two islands. Build with your team's terracotta inside the configured bounds. Map blocks, cages and goal columns are protected. The pickaxe can break placed blocks from either team.
- The kit includes a sword, bow, pickaxe, terracotta, golden apples and trimmed team armour. The bow gets one arrow, which regenerates four seconds after shooting. The golden apples restore health and provide absorption. Items and placed blocks refresh between points. A death refreshes the fallen player's kit.
- The clock runs while cages are open. The score leader wins at regulation expiry. A tie starts overtime and resets the arena. The next goal wins in overtime. If overtime expires, total team kills break the tie. Equal kills produce a draw.
- **Wind Bridge** adds wind charges. **Trident Rush** adds Riptide tridents, rain and shallow water channels. **Mace Finale** adds a mace for overtime. The sidebar shows goal dots, time and your kills. It shows your current progression rating when the ranked service supplies one for that queue.
- Use `/bridge layout set 123456` in the lobby to assign six hotbar slots in this order: sword, bow, pickaxe, blocks, apples, mutator. Each digit must be different and between 1 and 9. `/bridge layout` shows the selection and `/bridge layout reset` restores defaults.

## Layout persistence

Managed servers load the player's `bridge.hotbar` preference and save lobby edits to the network. If the preference is empty and the server has a valid layout from older Paper player data, Bridge imports it once. Local edits remain active for the match if a save fails. In standalone play, edits stay in memory for the life of the server.

## Configuration

Server settings override `plugins/NexusBridge/config.yml`. Quotes around numeric settings preserve their string representation when set through `NEXUS_SETTINGS`.

| Key | Default and effect |
| --- | --- |
| `game.mode`, `teams.size` | `solo`. The mode determines team size unless explicitly overridden with 1, 2 or 4. |
| `game.min-players`, `game.max-players` | Official matches default to both teams full. Custom games default to a minimum of 2. The cap respects runtime player capacity. |
| `game.countdown-seconds`, `game.disconnect-grace-seconds`, `game.kill-credit-seconds`, `game.recycle-seconds` | 5, 20, 8, 10 |
| `bridge.goals-to-win`, `bridge.cage-seconds`, `bridge.match-seconds`, `bridge.overtime-seconds` | 5, 3, 480, 90 |
| `bridge.arrow-cooldown-seconds` | 4 |
| `bridge.mutator` | `rotation`. Set `none`, `wind`, `trident`, or `mace` to pin a selection. |
| `bridge.rotation.days-per-entry`, `bridge.rotation.entries` | 1 day per entry, `none,wind,trident,mace`. The UTC day selects the mutator at startup. |
| `bridge.arena.*` | Floor Y, island spacing and dimensions, center and lane widths, goal and cage dimensions, build/void limits, and block writes per tick. See the bundled YAML. |
| `bridge.kit.*` | Gear materials, stack counts, Riptide level and trim registry keys. See the bundled YAML. |

## Results

Bridge sends deltas through the Game API result pipeline under `game_type=bridge` and the configured `MatchResult.mode`. Ranked winners feed Progression in eligible games during an active season.

| Stat | Meaning |
| --- | --- |
| `games_played` | One per match starter. |
| `wins` | One per member of the winning side. |
| `losses` | One per member of the losing side. Draws award neither. |
| `goals` | Enemy goals entered by the player. |
| `kills` | Opponent deaths credited by the shared recent-hit window, including credited void falls. |
| `deaths` | Combat, void and own-goal deaths, plus expired disconnects. |
| `assists` | Other distinct attackers within the credit window. |
| `damage_dealt` | Whole health points of accepted damage, accumulated by Game API. |

## Build and verify

Run `./gradlew :games:bridge:build --console=plain` with Java 25. Install the shaded `nexus-bridge` jar and NexusCore on Paper 26.3 or use `./gradlew :games:bridge:runServer`.

Run `python3 tools/bots/local.py bridge` using the [headless client fixture](../testing-e2e.md). The two-bot scenario observes cage release, walks one bot into two goals, checks the cage reset and winner, and requires the standalone result and clean Paper recycle.
