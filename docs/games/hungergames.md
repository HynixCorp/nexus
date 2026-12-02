# Hunger Games

One Paper instance hosts a solo, duos, or modern solo match. Matchmaking parties that fit the duos team size are seated together. Official games start once the arena is ready and the lobby has enough online entrants. On a custom game, the server owner or a player with `nexus.hungergames.host` uses `/hg start` or `/hg cancel`. Falling below the minimum cancels a lobby countdown. The roster locks when players move to their pedestals.

## Playing a match

Wait in the glass gallery above the cornucopia. Hold your pedestal until the horn. The center has tier-two chests. The houses have tier-one chests. PvP opens after grace. Hold the compass in either hand to track the closest online opponent. Duos share a team victory when either partner survives.

Regular refills replace the contents of the center and house chests. Open chests close at the announcement. The new contents are generated on the next open, so a refill needs no world scan or chunk loads. The feast opens once at the announced coordinates and has a separate, stronger loot table.

Spectators and eliminated players earn sponsor points while watching after the horn. Use `/hg sponsor` to select a living tribute and a parcel. The shop checks the balance, cooldown and recipient again at purchase. Supplies that exceed the recipient's inventory space drop at their feet.

After grace, the remaining field size or elapsed match time can trigger deathmatch. Survivors return to their pedestals and the border shrinks around the cornucopia. The last team wins. Simultaneous elimination or multiple surviving teams at the final deadline produce a draw. The session reports results and requests an instance recycle.

## Running and testing

From the repository root with Temurin 25 installed, run the following commands.

```sh
./gradlew :games:hungergames:build --console=plain
NEXUS_GAME_TYPE=hungergames ./gradlew :games:hungergames:runServer
```

The build includes the unit tests and produces the deployable `games/hungergames/build/libs/nexus-hungergames-*-all.jar`. The dev server loads NexusCore and the game plugin. For a short two-player solo match, start the dev server with the following environment.

```sh
NEXUS_GAME_TYPE=hungergames \
NEXUS_SETTINGS='{"game.mode":"solo","hungergames.min-players":"2","hungergames.seed":"17","hungergames.grace-seconds":"5"}' \
./gradlew :games:hungergames:runServer
```

A match uses an ephemeral world. A fixed seed reproduces the island, landmarks and pedestal layout for the same settings. The instance logs the selected seed at startup. Stop the local dev server and remove the module's generated `run/` directory after testing.

## Settings

Server settings override the plugin's `config.yml` at startup. Entries in the table use the `hungergames.` prefix. The separate `game.mode` accepts `solo` and `duos`. The shared `game.disconnect-grace-seconds` defaults to zero in this game. An operator can grant a reconnect window. Shared team friendly-fire and kill-credit settings also apply.

| Setting | Default | Effect |
|---|---:|---|
| `seed` | random | A signed 64-bit seed or a fresh random seed |
| `radius` | 150 | Island radius in blocks, 64–256 |
| `pedestals` | 24 | Participant cap, 2–48, capped by server capacity |
| `min-players` | 4 | Online entrants needed to start, at least two for solo or three for duos |
| `houses`, `trees` | 10, 160 | Outer landmarks and tree placement attempts |
| `chunks-per-batch` | 3 | Maximum simultaneous chunk preparation requests, 1–8 |
| `lobby-countdown`, `pedestal-countdown` | 30, 10 | Lobby and pedestal countdowns in seconds |
| `early-leave` | teleport | `teleport` returns a mover to the pedestal. `explode` disqualifies them with an explosion effect |
| `grace-seconds` | 45 | PvP protection after the horn |
| `refill-seconds` | 240 | Regular chest refill interval after the horn, ending at deathmatch |
| `feast-seconds`, `feast-warning` | 360, 45 | Feast time after the horn and advance notice, in seconds |
| `deathmatch-players`, `deathmatch-seconds` | 4, 720 | Start deathmatch at or below this player count, or at this many seconds after the horn |
| `border-shrink-seconds`, `final-diameter` | 120, 5 | Border shrink duration and final width in blocks |
| `final-seconds`, `recycle-seconds` | 60, 15 | Time allowed at the final border and time to recycle after a result |
| `sponsor.earn-interval`, `sponsor.points-per-interval` | 10, 1 | Online spectator seconds per award and point value |
| `sponsor.point-cap`, `sponsor.cooldown-seconds` | 20, 45 | Maximum balance and minimum seconds between gifts |

Edit `plugins/NexusHungerGames/loot.yml` to change the three weighted tables and the sponsor menu. Each table has an inclusive roll-count range and weighted entries with optional stack and enchantment-level ranges. Each parcel has a fixed material, amount and price. Restart the match instance to apply edits.

## Modern mode

Choose `modern` when creating a **Custom Hunger Games** match or enqueue for `hungergames-modern`. Set `hungergames.loot-set=modern` to use the package with another team mode. It uses `loot-modern.yml` for wind charges, breeze rods, enchanted crossbows, and trimmed armor. The hunt border shrinks toward the cornucopia. Display-entity parachutes carry feast-tier chests to announced coordinates. Deathmatch grants a mace to each remaining tribute.

| Setting | Default |
| --- | --- |
| `hungergames.modern.hunt-shrink-seconds` | 300 |
| `hungergames.modern.supply-interval-seconds` | 45 |
| `hungergames.modern.supply-count` | 4 |
| `hungergames.modern.supply-height` | 20 |
| `hungergames.modern.finale-mace` | true |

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
| `chests_opened` | Successful chest opens, including repeat opens. |
| `chests_looted` | Distinct arena chests from which the contender takes items. |
| `sponsors` | Sponsor parcels sent by participants who are now spectating. |
| `sponsors_received` | Sponsor parcels received by a contender. |

Spectator-only joins do not generate participant rows. Their sponsor gifts still count for the recipient.


The simulated match test exercises arena readiness, the lobby countdown, pedestal release, elimination, the winner report, and the recycle request. Arena preparation, weighted loot and refill-on-open use the shared game framework.
