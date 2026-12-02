# Arcade

Arcade runs one game or a party rotation on a disposable Paper server. Set `game.mode` to a game ID or to `mixed`. The default rotation runs the first six games in the table. Dragon Escape is available on its own or in a chosen rotation.

| Game ID | Play and win |
| --- | --- |
| `blockparty` | Match the block shown in your hotbar before the music stops. The other tiles vanish. Each call gets faster. Pick up a rescue feather or a speed boost at the centre when one appears. The last dancer wins, or all remaining dancers share the win at the round limit. |
| `prophunt` | Hiders blend in as blocks and item props in a procedural market. Use the hook to snap to a clear tile or to unlock, the bell to taunt once the seekers are released, or the feather to sprint. Seekers aim and use their spyglass to search. Hiders win if any remain when time runs out or the seekers are all gone. Seekers win by finding all hiders. |
| `holeinthewall` | Move through the openings in the approaching walls. A solid part of a wall pushes you toward the back edge. The last runner wins. At the wall limit, remaining runners with the most clean passes win. |
| `zombies` | Survivors have a sword with a limited number of successful strikes and a limited arrow supply. Infected players respawn, and caught survivors turn into infected. Survivors still standing at the deadline win. If infection spreads to every remaining player, the original infected who are still playing win. If all original infected have left, the remaining infected can win. |
| `paintball` | Red and Blue tag opponents with snowballs and immediately respawn. A killstreak grants temporary rapid fire. The first team to the kill limit wins, or the leading team wins when time runs out. Equal scores at the time limit draw. A team also wins if all opponents forfeit the round. |
| `quake` | Click with the hoe to fire an instant railgun shot. Cover blocks the beam. Use the wind charge to dash in the direction you face. Reach the frag limit, outlast forfeiting opponents, or lead when time runs out. A nonzero lead shared at the time limit gives co-winners. Zero frags with multiple players is a draw. |
| `dragonescape` | Jump across the platforms to the copper deck before the dragon reaches you. The dragon sweeps away each section behind the runners. Players who reach the finish on the first finishing tick win. If nobody finishes, the race is a draw. |

## Official queues and hosting

The chart provides a warm `arcade-mixed` fleet and demand-based `arcade-blockparty` and `arcade-prophunt` fleets. Every mode is selectable on the **Custom Arcade** template, which defaults to private visibility and requires Plus. Share the private server with members through the normal hosting controls. [Hosting and access](../product.md)

The custom game owner or a player with `nexus.arcade.host` can use these commands in the waiting lobby.

| Command | Effect |
| --- | --- |
| `/arcade host rotation` | Show the current rotation. |
| `/arcade host rotation blockparty,prophunt,quake` | Replace a mixed rotation before starting. Supply one to twelve game IDs in order. Repeated games are allowed. |
| `/arcade host start` | Start the countdown once the minimum number of players is online. |
| `/arcade host cancel` | Return to the waiting lobby during the countdown. |

The plugin preloads an arena footprint and replaces its layout between games. Late arrivals watch as spectators. Eliminated players watch the rest of that game and return for the next one. A disconnect forfeits the current game. Rejoin within the platform's reconnect grace to participate in the next game. Players removed for inactivity spectate for the rest of the match. The AFK check pauses for locked props and for players still held at their starting position.

## Settings

The shipped [config.yml](../../games/arcade/src/main/resources/config.yml) is the source of defaults. Template settings override keys such as `game.mode`, `arcade.rotation`, `arcade.seed`, and `arcade.<game>.<setting>`. Set `arcade.seed` to an integer to reproduce the procedural layouts and initial team assignments with the same roster. Block Party's song is a Minecraft sound key played in the Records category. Hole in the Wall masks use three rows from bottom to top, separated by slashes. Use `.` for openings and `#` for solid cells.

## Scoring and result stats

Each match reports `game_type=arcade` and the selected mode. A standalone game gives `wins` to its winners. In mixed mode, each game awards 5, 3, and 1 party points to the first three places by default. Co-winners share first place. Other eligible players rank by their recorded performance, with ties sharing a place and skipping the occupied positions. Performance means safe drops, props found, walls passed, infections plus infected kills, tags, frags, or greatest forward distance in the order of the game table. Draws only award earned taunt bonuses. Eligible hiders can earn one point for each of their first three taunts by default.

The final podium uses total points. Players who are online and still eligible share a place when they have the same total. All players tied for first on a positive total receive `wins`. Forfeits exclude players from the current game's points. Points recorded in prior games are retained in their result stats.

| Key | Delta |
| --- | --- |
| `games_played` | One per entrant at match start. |
| `wins` | One per match winner. |
| `kills` | One per credited Prop Hunt find, Zombies infection or infected kill, Paintball tag, or Quake frag. |
| `deaths` | One per gameplay elimination, conversion or combat respawn, or expired platform disconnect grace during the match. |
| `points` | Placement and Prop Hunt taunt points awarded in mixed mode. |
| `blockparty_rounds_survived` | One per resolved floor drop the player survives. |
| `prophunt_hider_wins` | One when the player survives a hider victory. |
| `prophunt_seeker_wins` | One per winning seeker. |
| `prophunt_seeker_kills` | One per hider found. |
| `prophunt_taunts` | One per successful taunt, including taunts beyond the mixed scoring cap. |
| `holeinthewall_walls_passed` | One per wall the player passes without hitting a solid cell. |
| `zombies_survivor_wins` | One per surviving player on a survivor victory. |
| `zombies_infected_wins` | One per infected player awarded the victory. |
| `zombies_infections` | One per survivor converted by the infected player. |
| `zombies_infected_kills` | One per infected player defeated by the survivor. |
| `paintball_kills` | One per credited opponent tag. |
| `quake_frags` | One per credited railgun frag. |
| `dragonescape_finishes` | One per player who reaches the finish on the winning tick. |

Cosmetic hooks run for credited kills and deaths, Paintball snowballs, Zombies arrows, and the match victory.

## Verification

```sh
./gradlew :games:arcade:build
python3 tools/bots/local.py arcade-blockparty
python3 tools/bots/local.py arcade-mixed
```

The client fixtures position a safe dancer and an unsafe dancer using the colour called by the live game. They leave the floor drop and result to the plugin. The mixed fixture also waits for Prop Hunt, seeker release, the final podium, and Paper to exit after reporting the result. See the [bot harness guide](../testing-e2e.md).
