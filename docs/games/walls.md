# Walls

Four keeps share a square, seed-generated basin. Each quadrant has the same distribution of timber and ore, a winding cave, and a copper-and-tuff trial chamber with a Breeze spawner and supply barrel. The paths meet at a polished-tuff courtyard. During preparation, each team can mine, craft and build in its own quadrant. The divider extends through the buildable space as a movement and editing boundary, including above and below the visible walls.

After ten minutes the walls come down in batches. The completion announcement opens enemy combat and starts a shrinking world border centred on the courtyard. The last team with a player in contention wins. Eliminated players spectate. Disconnected players count towards their team's survival during the shared reconnect grace period.

## Queues and hosted games

| Queue | Team cap | Lives |
| --- | --- | --- |
| `classic` | Four teams of four | Empty starting inventories. Every death is final. |
| `classes` | Four teams of ten | Each keep has a glowing core. While it stands, deaths return defenders to their keep. |

An enemy can mine a core after the walls fall. Explosions and teammates cannot break it. When the border overtakes a core, the keep also loses its respawns. A death's outcome is decided when it occurs. Destroying the core while its defender is on the respawn screen still allows that defender's earned respawn.

In the lobby, choose **Custom Walls** in the host flow, select a mode and use **Private** visibility to limit admission to members. The template follows the network's Plus hosting tier. The owner or a player with `nexus.walls.host` starts or cancels the countdown with `/walls host start` and `/walls host cancel`. A match needs two opposing sides. Official matches start automatically. Party assignments arrive through `nexus:assignment`. Manual `/team` rosters and solo players fill the remaining seats. Oversized groups can span keeps.

## Free classes

Use `/walls class <id>` before the countdown finishes and `/walls ability` during play. Managed servers remember the selection in slot 0 of the `walls.class` preference. Standalone servers store it in player data. If a network save fails, the choice still applies to the current match. Every class and ability is available to every Classes player.

| Class ID | Ability | Default cooldown |
| --- | --- | --- |
| `slipstream` | The scout receives a wind charge to throw or use for mobility. Default class. | 15 s |
| `bellforge` | The bruiser holds their mace to gain four seconds of Resistance I. | 45 s |
| `reedwatch` | The ranger instantly loads an empty crossbow in their main hand. Starts with a crossbow and two arrows. | 24 s |
| `kilnhand` | The engineer activates the keep's crafter. It deposits bread into the adjacent supply barrel immediately and twice more at four-second intervals. Removing either station or filling the barrel stops production. | 45 s |
| `dewkeeper` | The healer holds a brush to restore five health points to each injured teammate within six blocks, including themselves. | 35 s |

The bruiser's mace, ranger's crossbow and healer's brush carry through a core respawn if carried at death. Other inventory follows survival drops. Cooldowns persist across deaths.

## Configuration

Server settings override the bundled `plugins/NexusWalls/config.yml`.

| Key | Default |
| --- | --- |
| `game.mode`, `teams.size` | Classic, four per side. Classes defaults to ten per side. |
| `game.min-players`, `game.max-players` | Minimum four for official queues, two for hosted games. Capacity is bounded by four teams and the server's seat limit. |
| `game.countdown-seconds`, `game.recycle-seconds` | 12 each |
| `walls.prep-seconds`, `walls.border-seconds`, `walls.final-width` | 600 s of preparation, 360 s of shrink, nine blocks across the final courtyard |
| `walls.arena-radius`, `walls.wall-height`, `walls.drop-columns-per-tick` | 40, 20 and 6 |
| `walls.core-material` | OCHRE_FROGLIGHT |
| `walls.class.<id>.*` | Cooldowns, grant sizes, effect durations, healing radius, and crafter product and batch timing. See the bundled class table. |

## Match results

Walls reports `game_type=walls` and the queue mode through Game API. The platform handles verified progression and coin rewards for eligible matches. Private hosts use the platform's default custom-game reward policy.

| Stat | Count |
| --- | --- |
| `games_played` | One per match starter |
| `wins`, `losses` | One per member of the winning or losing roster, including eliminated teammates. A draw awards neither. |
| `kills`, `deaths`, `assists`, `damage_dealt` | Shared recent-hit attribution across both respawnable and final lives |
| `final_kills` | Credited eliminations that end the opponent's participation |
| `cores_destroyed` | Enemy cores personally broken |
| `slipstream_activations`, `bellforge_activations`, `reedwatch_activations`, `kilnhand_activations`, `dewkeeper_activations` | Successful uses of the corresponding class ability |
| `supplies_produced` | Items the engineer's crafter actually added to the supply barrel |

CosmeticHooks receives player kills with the final flag, deaths, projectile launches, victories and the `core` objective. NexusCore owns chat and tab identity composition.

## Verification

Run `./gradlew :games:walls:build` with Java 25. Run `python3 tools/bots/local.py walls --built-plugins` with the staged core and Walls jars. The hosted Classes scenario observes two real clients, divider removal, a credited melee kill and respawn, a client-mined core, the final fight, winner announcement and standalone result delivery.
