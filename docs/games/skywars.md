# SkyWars

NexusSkyWars runs one ephemeral match per Paper server. Players loot their island, bridge to side islands or the center, and fight until one player or team remains. Maps are generated in a disposable void world.

## Build and run

With Java 25, run `./gradlew :games:skywars:build --console=plain`. The deployable jar is `games/skywars/build/libs/nexus-skywars-0.1.0-SNAPSHOT-all.jar`. Install it with NexusCore on Paper 26.3, or run `./gradlew :games:skywars:runServer --console=plain` for a local server containing both plugins. Join with two clients to start an official-style match. The standalone server stops after the result when the recycle timer expires.

The owner of a `CUSTOM_GAME` server or a player with `nexus.skywars.host` can use `/skywars host start` and `/skywars host cancel`. Custom matches wait for the host. Official matches start when the minimum is met and the arena is ready. Departures can cancel a countdown if too few players or opposing teams remain. Use `/skywars kits` before the cages open and `/spec` to spectate living players.

## Match rules

- The default layout has 12 solo, 8 doubles, or 6 teams-of-four islands. Each spawn island has a glass cage and three chests. The first seated teammate’s equipped cage cosmetic sets the color for the whole cage. There are four side islands and four stronger chests on the center island by default. A fixed seed reproduces island positions, block palettes, and chest loot across all three stockings when the same configuration is used.
- The event clock starts when cages open. Loot chests refill twice, including unopened chests. Sudden death then shrinks the border or raises the height at which the void eliminates players. If multiple teams remain at the time limit, the match is a draw.
- Eggs and snowballs knock back opponents. A void elimination credits the last accepted attacker within the configured window, including projectile hits that caused no damage. Eliminated players can spectate while the match continues.
- A surviving team wins as a group, including teammates eliminated earlier. Matchmaking parties that fit the selected team size spawn together. Reconnecting players retain their place during the disconnect grace period.

## Configuration

Set server overrides through `NEXUS_SETTINGS`. The plugin saves `config.yml`, `loot.yml`, and `kits.yml` under `plugins/NexusSkyWars` on first run. Restart to apply changes to these files.

| Key | Default |
| --- | --- |
| `game.mode` | `solo`. Also accepts `doubles` (alias `duos`), `teams-4`, `insane`, `vault`, and `elytra-start`. |
| `game.max-players` | Island count × team size, capped by server capacity. Optional lower cap. |
| `game.disconnect-grace-seconds`, `game.kill-credit-seconds`, `game.recycle-seconds` | 30, 10, 15 |
| `skywars.loot-mode` | `normal` or `insane` |
| `skywars.vault` | Enabled in Vault mode. Set it to `true` to add vaults to another mode. |
| `skywars.seed` | `random` or a signed 64-bit integer. Quote fixed seeds in JSON overrides to preserve precision. |
| `skywars.spawn-islands.{solo,doubles,teams-4}` | 12, 8, 6 |
| `skywars.min-players.{solo,doubles,teams-4}` | 2 per mode |
| `skywars.countdown-seconds` | 10 |
| `skywars.arena.{height,spawn-radius,side-radius,center-radius,side-islands,island-gap,blocks-per-tick}` | 80, 7, 4, 12, 4, 7, 1400. Use 0 side islands to disable them. |
| `skywars.events.{first-refill-seconds,second-refill-seconds,sudden-death-seconds,match-limit-seconds}` | 90, 180, 270, 540. Set in strictly increasing order. |
| `skywars.sudden-death.type` | `border-shrink` or `rising-void` |
| `skywars.sudden-death.{void-base-y,void-rise-per-second,border-shrink-seconds,final-border-size}` | 35, 0.9, 90, 12 |
| `skywars.projectiles.{knockback,lift}` | 0.65, 0.22 |
| `skywars.elytra-start.{cage-rise,rockets}` | 20 extra cage blocks, 6 rockets per player |

Each loot mode has `spawn`, `side`, and `center` tiers in `loot.yml`. Guaranteed entries appear every time. Weighted pool entries are sampled without replacement. Stack sizes, roll counts, and enchantment levels accept inclusive ranges such as `2..4`.

`kits.yml` defines the default kit and six alternatives. An optional `permission` on a kit gates selection and is checked again at cage release. Use kit permissions only for gameplay configuration. The default kit must be available to everyone.

**Custom SkyWars** offers the same modes as the fleets. **Insane** adds wind charges, Density maces, and trimmed gear to the Insane tables. **Vault** replaces the middle chests with vanilla trial vaults. A credited elimination earns a key, and each vault can reward the same player once. **Elytra Start** lifts the cages and equips every player with an elytra and a small stack of rockets.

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
| `void_kills` | Credited kills caused by the void or the rising void threshold. |
| `arrows_hit` | Eligible standard and spectral arrow hits on opponents. |
| `chests_opened` | Distinct generated loot chests opened by the entrant. |

The simulated match test starts from the lobby, opens the cages, credits a snowball-assisted void elimination, and checks the winner report and recycle request. Void kills use the shared kill-credit window and appear in the framework kill feed.
