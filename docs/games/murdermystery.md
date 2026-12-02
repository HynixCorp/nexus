# Murder Mystery

Murder Mystery runs on Paper 26.3 with Java 25 and NexusCore. Build the plugin with `./gradlew :games:murdermystery:build`. The deployable jar is `games/murdermystery/build/libs/nexus-murdermystery-0.1.0-SNAPSHOT-all.jar`. For standalone play, use `./gradlew :games:murdermystery:runServer` and join with three clients for Classic. The server recycles after the match result.

The game generates a mansion in a disposable world. A central hall connects two wings of rooms, with two doors into the hall per room and passages between adjoining rooms. Bookshelves form hiding places. Each round uses randomized spawn positions and gold locations within the layout. The sidebar shows the player's private role, time remaining, and the current mode's objectives or status. Roles and targets appear only to the player assigned them.

## Modes

| Queue mode | Minimum players | Rules |
| --- | ---: | --- |
| `classic` | 3 | One murderer, one detective, and innocents. The innocents and detective win when all murderers are eliminated or time runs out with someone on their side alive. The murderer wins when that side is eliminated. |
| `double-up` | 5 | Two murderers, two detectives, and innocents. Both murderers must fall to secure an early win for the innocent side. Both detective bows can be dropped and recovered independently. |
| `infection` | 3 | One infected starts with a knife. Survivors have reloading bows. A knife hit converts a survivor, and an infected hit by an arrow respawns. The final survivor wins by surviving a configurable 15-second window or reaching the match time limit. If multiple survivors reach the limit, they all win. All current infected win when every survivor has converted or been eliminated. |
| `assassins` | 2 | Each assassin receives a private target and is hunted by another assassin. Knives can eliminate a target or the assassin hunting the wielder. After an elimination, the victim's hunter inherits the victim's contract. The last assassin wins. Time running out with multiple assassins alive is a draw. |

In Classic and Double Up, the murderer can select their knife for a one-hit melee strike or right-click to throw it. The thrown knife travels as an item display and stops at the first wall or player. Right-click **Adrenaline** for a short speed boost or **Echo** to simulate a death sound where you aim. The sidebar lists living assigned innocents and the number of detective bows armed and dropped. Role weapons start off the selected hotbar slot.

Detective bows get a fresh arrow after each shot and have a cooldown. Eliminating a detective or a bow successor drops a glowing bow. Unarmed innocents and innocents with a gold bow receive a compass that points toward the nearest drop. Walking over the bow equips it without changing the player's original role. Walking over gold builds toward a one-shot bow and arrow. An innocent with a one-shot bow can bank enough gold for one replacement shot. If a player on the innocent side shoots another member of that side, both are eliminated and neither receives kill credit.

Eliminated players spectate. Disconnecting mid-match forfeits the match, and inactivity triggers a warning and then a forfeit. In Classic and Double Up, eligible teammates can share the win after elimination. Role weighting uses only an in-memory draft. The current server lifecycle runs one match per server, so a new server starts with fresh odds. No purchases or permissions influence the draft.

## Private matches

On Plus or Pro, choose **Custom Murder Mystery** and select any mode when creating the server. It defaults to private visibility. The owner or a player with `nexus.murdermystery.host` uses `/murdermystery host start` to request a countdown once the selected mode's minimum is online. `/murdermystery host cancel` clears the request or cancels the countdown. Losing the minimum roster cancels the countdown. The match ends with the same result and recycle flow as an official game.

Classic keeps one warm server. The Double Up, Infection, and Assassins fleets scale up on queue demand. All four fleets are disabled by the local development Helm values.

## Configuration

The plugin saves `config.yml` under `plugins/NexusMurderMystery`. A server template or `NEXUS_SETTINGS` can override the same dotted keys. Apply file changes with a restart.

| Keys | Defaults |
| --- | --- |
| `game.mode`, `game.max-players`, `game.recycle-seconds` | `classic`, 16, 15 |
| `murdermystery.min-players.{classic,double-up,infection,assassins}` | 3, 5, 3, 2 |
| `murdermystery.{countdown-seconds,time-limit-seconds}` | 10, 300 |
| `murdermystery.{afk-seconds,afk-warning-seconds,ambience-seconds,reminder-seconds}` | 75, 12, 24, 60 |
| `murdermystery.arena.{height,rooms-per-wing,room-width,room-depth,hall-width,blocks-per-tick}` | 80, 3, 12, 10, 5, 1200 |
| `murdermystery.weapons.{bow-cooldown-seconds,throw-cooldown-seconds,throw-range,throw-speed-blocks-per-second}` | 3, 7, 24, 24 |
| `murdermystery.weapons.{sprint-cooldown-seconds,sprint-duration-seconds,decoy-cooldown-seconds}` | 25, 3, 25 |
| `murdermystery.gold.{cost,spawn-seconds,initial-piles}` | 10, 3, 6 |
| `murdermystery.infection.{last-survivor-seconds,spawn-protection-seconds}` | 15, 2. A zero final survivor window awards the win immediately. |

## Stats and cosmetics

Match results carry per-player deltas. The keys below are emitted when their event occurs.

| Keys | Meaning |
| --- | --- |
| `games_played`, `wins` | Match starts and winner awards in any mode |
| `kills`, `bow_kills`, `deaths` | Credited kills, credited bow kills, and deaths in any mode. Deaths include forfeits, conversions and infected respawns. |
| `wins_as_murderer`, `wins_as_detective`, `wins_as_innocent`, `kills_as_murderer`, `gold_collected` | Classic and Double Up wins by original role, murderer kills, and gold pickups |
| `infection_games_played`, `infection_wins`, `infection_wins_as_survivor`, `infection_wins_as_infected` | Infection results. Wins use the role at the end of the match. |
| `infection_kills`, `infection_bow_kills`, `infection_deaths`, `infection_conversions`, `infection_times_converted` | Infection combat totals, conversions credited to the attacker, and conversions suffered by the victim |
| `assassins_games_played`, `assassins_wins`, `assassins_kills`, `assassins_deaths` | Assassins results and combat totals |

Nexus cosmetic hooks receive credited kills, physical deaths, fired arrows and victory. Knife displays use the game's built-in item model.

## Verification

`./gradlew :games:murdermystery:build` runs the role and mode rule tests, mansion geometry and knife collision tests, and MockBukkit checks for equipment, eliminations and reporting.

`python3 tools/bots/local.py murdermystery` starts a standalone Classic match with three real clients. It checks the private role titles, the innocents' time-limit victory, the standalone match result, and clean recycle. The fixture follows the [multiplayer testing guide](../testing-e2e.md).
