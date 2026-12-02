# Bed Wars

Protect your bed, bridge out for resources, and destroy enemy beds to cut off respawns. The last team in contention wins. Each match uses a freshly generated Atoll arena with base islands, diamond islands and an emerald centre.

| Queue | Team size | Islands | Seats | Default minimum |
| --- | ---: | ---: | ---: | ---: |
| Solo | 1 | 8 | 8 | 2 |
| Doubles | 2 | 8 | 16 | 4 |
| Fours | 4 | 4 | 16 | 8 |

Use `/team invite <player>` and `/team accept` before a match to play together. The match assigns the remaining players to teams. Use `/tc <message>` or prefix a message with `@` for team chat. `/shout <message>` sends a message across teams during Doubles and Fours.

## Quick Buy persistence

Managed servers store the ordered offer IDs in the player's `bedwars.quickbuy` preference, so pins follow the player across matches. Quick Buy keeps edits for the current match through respawns, reconnects and network save failures. Standalone servers keep Quick Buy edits in memory.

## Resources and shops

- Bases produce iron and gold. Forge upgrades speed production and add an emerald source. Diamond and emerald island generators upgrade on the match clock. Their floating displays show the tier and time until the next drop.
- Use the villagers at your base for the **Item Shop** and **Team Upgrades**, or use `/bedwars shop` and `/bedwars upgrades` from within reach. Iron, gold and emeralds buy blocks, weapons, tools, armour, potions and utilities. Diamonds buy team upgrades and traps. Every offer displays its price before purchase.
- Select **Edit Quick Buy** and click offers to pin or unpin them. Pinned items appear in selection order.
- Armour and shears are permanent. Purchased pickaxes and axes return on respawn and step down one tier on death, to a minimum of tier one. Each respawn starts with a wooden sword. Team upgrades persist through deaths.
- Traps fire in purchase order when enemies enter the base. Alarm exposes invisible players, It’s a Trap applies blindness and slowness, Counter-Offensive boosts nearby teammates, and Miner Fatigue slows the intruder's mining. Magic Milk lets a player enter without spending a queued trap.

## Objectives and protection

Only opponents can break a team's bed. A player who dies while the bed is intact watches as a spectator until their respawn timer ends. Breaking a bed removes subsequent respawns. Players who were already waiting keep their earned respawn. When the last remaining player on a team is eliminated, the team is out. Disconnecting reserves the player's place for 45 seconds by default. Returning after the grace period puts them in spectator mode.

The sidebar marks intact beds with ✔, eliminated teams with ✘, and bedless teams with their remaining player count. It also shows the next timed event. On default settings, the game destroys all intact beds at 22 minutes, spawns team dragons at 24 minutes, and draws at 29 minutes if multiple teams remain. Dragon Buff adds a second dragon. Dragons target enemies with fireballs and deal no damage to the owning team.

Players can break beds and player-placed blocks. Building stays within the arena height limits and away from spawns, shops, generators and vaults. Opponents cannot enter active enemy spawn and shop areas. Players in their safe areas cannot damage opponents from inside them, and enemy dragons can still hit those areas during sudden death. Temporary respawn protection ends when the player attacks. Blast-proof glass, beds and the procedural terrain survive explosions.

## Weekly mutators

The weekly rotation advances every Monday at 00:00 UTC from `bedwars.mutator-epoch`. The match announces and publishes its selected mutator. Set `bedwars.mutator` to `none` for classic rules, `weekly` for the rotation, or to a specific mutator ID.

| Mutator | Play change |
| --- | --- |
| Wind Rush | The shop sells wind charges and single-use Breeze Rods. Players take less fall damage. |
| Mace Mayhem | The shop unlocks the mace at its configured late-game time. |
| Vault Raid | Players spend ominous keys from the shop to open native trial vaults around mid. The vaults preview and dispense the configured match supplies. |
| Crafter Forge | Teammates can load iron into their base's crafter. It produces iron blocks at a configured interval and leaves them in the crafter inventory. |

The mutator collection and its effects live under `bedwars.mutators` in [config.yml](../../games/bedwars/src/main/resources/config.yml). The `mutator` property on an offer in [shop.yml](../../games/bedwars/src/main/resources/shop.yml) controls its availability. Add a label in [lang/en_US.yml](../../games/bedwars/src/main/resources/lang/en_US.yml) for a new ID.

## Hosting and configuration

**Custom Bed Wars** is a Plus template in the lobby. Pick the mode, mutator and visibility when creating the game. The owner or a player with `nexus.bedwars.host` can use `/bedwars host start` and `/bedwars host cancel`. Custom lobbies wait for the host to start. Access to a private lobby follows the normal platform membership rules.

The official `bedwars-solo`, `bedwars-doubles` and `bedwars-fours` fleets set `game.mode` and `teams.size`. If only one is present, it determines the layout. When setting both, give a consistent pair. `game.min-players` overrides the minimum from the mode, with a floor of one full team plus one player. Configure map geometry, protected areas, life and event timers, generator schedules and utility behaviour in `plugins/NexusBedWars/config.yml`. Prices, quantities, upgrades, trap costs and the starting Quick Buy layout live in `plugins/NexusBedWars/shop.yml`.

## Match result stats

The game reports deltas through Game API and uses `MatchResult.mode` for per-mode wins and winstreaks.

| Stat | Counts |
| --- | --- |
| `games_played` | One per entrant when play starts |
| `wins`, `losses` | Winning and losing rosters in a decided match. A draw gives neither. |
| `kills`, `deaths` | Every credited kill and player death, including final kills and disconnect grace expirations |
| `final_kills`, `final_deaths` | Kills and deaths that eliminate the victim |
| `assists` | Other attackers in the combat credit window when a player dies |
| `damage_dealt` | Whole damage points credited from combat |
| `beds_broken` | Enemy beds broken by the player |
| `beds_lost` | The player's team bed lost to an opponent or the timed bed-destruction event |
| `resources_collected` | Total items collected directly from generators |
| `iron_collected`, `gold_collected`, `diamonds_collected`, `emeralds_collected` | Items credited by resource |

## Verification

Run `./gradlew :games:bedwars:build :platform:game-api:test`. For the four-player real-client doubles fixture, run `python3 tools/bots/local.py bedwars` on the Mac mini following [the headless testing guide](../testing-e2e.md). The fixture uses console teleports for travel and void falls. The bots form teams, start the private match, earn and spend generated iron, dig out the bed, land melee hits, and observe the opposing team's elimination, victory and recycle.

## Egg Wars

On **Opal Roost**, each team guards a dragon egg on a crying-obsidian plinth. Strike an enemy egg three times to shatter it. Each egg accepts one hit per ten ticks across all attackers. A player who died before the egg broke keeps their pending respawn. Subsequent deaths are final. Sudden death shatters all surviving eggs at the usual Bed Wars deadline.

| Fleet | `game.mode` | Players per team | Seats |
| --- | --- | ---: | ---: |
| `bedwars-eggwars-solo` | `eggwars-solo` | 1 | 8 |
| `bedwars-eggwars-doubles` | `eggwars-doubles` | 2 | 16 |
| `bedwars-eggwars-fours` | `eggwars-fours` | 4 | 16 |

The production fleets start on demand with a zero-server buffer and a maximum of three replicas per mode. Development values disable all three.

Bridge across the outer stepping stones to find diamond and emerald pads on the central island. The pads show their production tier and next upgrade price. Right-click a public pad to spend two diamonds for tier two, then four for tier three. Each purchase speeds that pad for every team. At home, right-click the raw iron pad to buy the next Forge upgrade at the team shop’s normal price. Both purchase paths advance the same team upgrade.

Right-click your island’s smithing table with three diamonds in inventory to install an **Auto Forge**. Place four iron ingots inside the crafter. Every ten seconds it converts a batch into an end stone brick for fortifications. The item trader sells Wind Charges and single-use Breeze Rods under Utility for jumps between islands. Opal Roost halves fall damage.

Egg Wars uses the ordinary team upgrades, shops, Quick Buy preferences, matchmaking assignments and match results. Its fixed rules apply in all three queues. Tune hits, cooldown, public upgrade prices and installation cost under `bedwars.eggwars`, the crafter recipe and fall damage under `bedwars.mutators.eggwars`, and the item offer in `shop.yml`. Each match reports its Egg Wars mode. Player breaks emit the `egg` cosmetic objective and increment `eggs_broken`. Each defending roster member receives `eggs_lost` on a player break or timed shatter. The shared combat, resource and win counters keep their Bed Wars meanings.

Run `python3 tools/bots/local.py eggwars --built-plugins` for the four-client doubles fixture. Two pairs form teams, one player cracks and shatters the other team's egg, lands the hits credited for both final kills, and witnesses team victory and server recycle.
