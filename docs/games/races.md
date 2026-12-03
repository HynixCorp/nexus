# Races

Races is a Paper plugin with four independently queued modes. Select the mode with `game.mode`. Each queue starts a countdown once its course is ready and at least two players are present. Players assigned together get a window to arrive before the race starts. Late arrivals and eliminated or finished racers can use `/spec` to watch. Reconnect within the grace period to resume at your last checkpoint. A racer who remains inactive after the warning is moved to spectators.

| Mode | Course and win condition |
| --- | --- |
| `dropper` | Fall through each shaft's seeded staggered openings and land in the basin. A collision sends you back to the current shaft's platform. The first racer to clear every basin wins. |
| `deathrun` | Runners cross the hazard corridor with one life per round. Trappers use buttons from a separate gallery to open piston-controlled floor gaps, expose lava, fire arrows or push runners with wind. Each button has a recovery timer. Each runner who finishes earns a round point. If every runner is eliminated before anyone finishes, the remaining trappers earn a point each. Timeout with runners still active and no finishes draws the round. Trappers rotate across rounds and the highest match score wins, with shared victory on a tie. |
| `parkour` | Easy, intermediate and advanced sections progress from wider jumps to small platforms and trial-chamber-style tuff and copper obstacles. Cyan wind pads launch racers across long gaps. Touch the lime checkpoints in order. Falls return you to your last checkpoint. The first finisher wins. |
| `boat` | Steer an oak boat around packed and blue ice, clearing the lit checkpoints in order on each lap. Cross sparkling ice for one random pickup at a time. Right-click or use `/race use` to fire a speed boost, repel nearby boats with a wind gust, or drop a temporary slow trap in your wake. The first racer to complete every lap wins. All items come from the match. |

The first finish opens a shorter window for the remaining places. Finishing order is recorded on arrival, including when two racers finish in the same tick. Use `/race reset` to return to your last checkpoint in Dropper, Parkour or Boat Race. In a custom lobby, the owner or a player with `nexus.races.host` can run `/race host start` and `/race host cancel`.

## Times, results and preferences

`/race best` shows the fastest time for the current mode and course. Course IDs include the layout version, seed and mode length. Managed servers store the minimum in slot 0 of `races.best.<mode>.<course>`, as positive milliseconds encoded in UTF-8. Network access uses the game's workload credential and the platform's game-server reads setting. Standalone servers persist their records in the plugin data folder.

The plugin reports `game_type=races` and the selected mode through Game API. Query the progression stat leaderboard with `game_type=races`, `stat_key=best_time_ms` and `mode=dropper|deathrun|parkour|boat`. Each board period retains the shortest verified finish per player. The mode leaderboard includes finishes across course seeds. The preference tracks a single course. Times below `races.<mode>.minimum-best-ms` still count as finishes. The plugin excludes them from personal bests and result measurements. The default floors are 2 seconds for Dropper, 6 for Deathrun, 4 for Parkour and 8 for Boat. Existing personal records below the configured floor can be replaced by the next qualifying finish. [Progression leaderboards](../progression.md#lower-is-better-match-stats) · [Network preferences](../preferences.md)

| Stat | Meaning |
| --- | --- |
| `games_played` | One per match starter. |
| `wins` | One per match winner. |
| `finishes` | Completed runs. In Deathrun, this can count more than once per match. |
| `best_time_ms` | Fastest completed run in the match, in positive milliseconds. Players without a finish submit no measurement. |
| `resets` | Manual and automatic returns to a checkpoint. |
| `deaths` | Hazard and fall losses, plus AFK eliminations and expired reconnects counted by Game API. |
| `kills` | Deathrun runner losses credited to the trapper who triggered the trap. |

Races invokes `CosmeticHooks.objective` with `finish` for completed runs and the victory hook for the winning players. It uses NexusCore's identity and locale services.

## Configuration and testing

Server settings override [the bundled config](../../games/races/src/main/resources/config.yml). The default course seed is 173. A round has a 180-second limit, with up to 25 seconds after the first finisher. Race-level settings cover inactivity, finish timing and the block placement budget. Mode sections set shaft count, Deathrun rounds and traps, Parkour section count and boost strength, and Boat Race laps and pickup behavior. The chart supplies one fleet per mode. The arena builds in a disposable world with a bounded block budget. Between Deathrun rounds it restores changed tiles and removes temporary projectiles before rotating roles.

Build and test with `./gradlew :games:races:build` on Java 25. The protocol scenarios run with `python3 tools/bots/local.py races-dropper` and the corresponding `races-deathrun`, `races-parkour` and `races-boat` names. The fixture stages positions for falling, parkour jumps and boat travel. Paper processes the resulting collisions, gates, button input, items and finish order. Each scenario requires a standalone result and clean recycle. [Multiplayer fixture guide](../testing-e2e.md)
