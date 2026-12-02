# FightClub

## What players played on Epicube

| Confidence | Reconstructed rule | Evidence |
|---|---|---|
| High | Solo players fought one opponent at a time. Each pair occupied a separate section of the map. The winner advanced to another opponent. Everyone received starting equipment. Eliminations supplied better gear. The description explicitly distinguishes FightClub from the central chest rush and head mechanic of PvPSwap Duels. | [Daiiground’s French gameplay description, 2016](https://www.youtube.com/watch?v=MQFxd6iscnI), [Géralbert’s French server guide, 2017](https://www.bananatic.com/fr/jeux/minecraft-292/pr-sentation-du-serveur-epicube-9524) |
| Medium | Several duels took place in a round. Survivors fought again until the final produced a single champion. An odd survivor could advance with a bye. | [Alexp192’s bilingual player reconstruction, 1 June 2019](https://www.cubecraft.net/threads/introducing-fight-club.218893/) |
| Low | One account describes 24 starters with iron armour, a sword and food. Later rounds granted archery supplies, golden apples, enchantment books and XP for anvil upgrades. It also describes potions in the final. | The [2019 reconstruction](https://www.cubecraft.net/threads/introducing-fight-club.218893/) proposes a version for a different network after Epicube closed. Its quantities and network point payouts may be the author’s choices. |
| Unconfirmed | Pair selection, timeouts, the exact arena geometry and what waiting players could do. | [Jeanfils’s upload, 5 April 2016](https://www.youtube.com/watch?v=VEJHhwu6Onc) also identifies the game on Epicube. Its description provides no rules for these details. No original staff rulebook was verified. |

## Nexus interpretation

A field of 2–24 players draws opponents each round. Distinct pits allow every pair to fight at once. An odd entrant with the fewest previous byes advances automatically. A bye grants the round upgrade but earns no duel victory. The winner of the last duel takes the match regardless of their kill count.

Waiting players can watch from the stands. Survivors keep their gear and receive a configurable round reward. The stands have anvils for combining books before the next fight. Eliminated players and late arrivals spectate. The square stone rings, seating, health reset between fights, tie-break and timers are Nexus design choices. Combat uses the server’s modern Paper mechanics.

A disconnect during play forfeits the entrant’s place. When time expires, the next legal damaging hit wins. At the sudden-death deadline, higher health wins, then greater damage dealt in that duel, then the first seat in the shuffled draw. A timed decision awards a duel victory. Only combat eliminations award kills.

## Running a match

Build and run the rules tests with `./gradlew :games:fightclub:build --console=plain`. The deployable jar is `games/fightclub/build/libs/nexus-fightclub-<version>-all.jar`. For local play, use `NEXUS_GAME_TYPE=fightclub ./gradlew :games:fightclub:runServer` and join with two Minecraft 26.3 clients.

Official servers begin the countdown when the rings are ready and the minimum number of entrants is online. On a custom server, the owner, a player with `nexus.fightclub.host` or the console runs `/fightclub start`. During the countdown the same hosts can use `/fightclub cancel`. Dropping below the minimum cancels either countdown. To exercise host controls locally, add `NEXUS_SERVER_KIND=CUSTOM_GAME` and `NEXUS_OWNER_UUID=<player UUID>` to the environment.

The **Custom FightClub** template offers both tournament modes. `game.mode=modern` selects the modern kit. Both fighters use the same round gear. The bundled rotation starts with axes and shields, then switches to maces and wind charges. Winners carry armor and advancement rewards into the next round. Edit `round-gear` in `kits-modern.yml` to change the rotation.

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
| `rounds_won` | One per decided duel, including timed decisions and walkovers. Byes earn no duel win. |


## Settings

Flat server settings in `NEXUS_SETTINGS` override the nested keys in the plugin’s `config.yml`.

| Key | Default | Meaning |
|---|---:|---|
| `game.mode` | `solo` | Individual elimination tournament with `solo` or `modern` round gear |
| `fightclub.min-players` | 2 | Online entrants required to start |
| `fightclub.max-players` | 24 | Draw capacity, configurable up to 64 and capped by the server and `game.max-players` |
| `fightclub.countdown-seconds` | 15 | Time to enter before the roster closes |
| `fightclub.preparation-seconds` | 20 | Minimum time to upgrade gear after the last duel of a round |
| `fightclub.duel-seconds` | 90 | Regulation time for each wave |
| `fightclub.sudden-death-seconds` | 15 | Time for a decisive hit before adjudication |
| `fightclub.build-blocks-per-tick` | 512 | Maximum blocks inspected or written per tick |
| `fightclub.kit` | `classic` | Top-level kit name in `kits.yml` |
| `game.recycle-seconds` | 15 | Delay after declaring the result |

Each kit defines starter inventory slots, armour, numbered reward bundles and finalist potions. Books can be combined on the gallery anvils. Each reward grants XP levels directly, and the highest configured reward tier repeats for longer draws. The classic final grants speed, jump and healing potions to both fighters. Exact potion durations follow the current Minecraft item types. A separate network currency payout was omitted because the surviving detailed payout report concerns a proposed remake.

## Checking a multiplayer round

1. Join with four players and start a custom match. Confirm each pair occupies a different pit and can damage only its assigned opponent.
2. Finish one duel early. The survivor should keep their kit, receive the first upgrade bundle and be able to use the anvil while the other pair fights.
3. Join a fifth client during the match. It should enter spectator mode. Disconnect one of the remaining fighters and verify that their opponent advances while their returning session spectates.
4. Allow the final to enter sudden death. The next legal damaging hit should decide it. A final with no further hits should resolve at the deadline and recycle after the result.

The simulated match test builds the rings, advances the lobby countdown, resolves a final duel, and checks the winner report and recycle request. The shared game framework supplies ring building and tournament pairing.
