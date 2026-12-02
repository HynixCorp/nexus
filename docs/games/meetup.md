# UHC Meetup

UHC Meetup is the final fight of a UHC match in a generated arena. Each entrant gets a weighted equipment roll that spends the same points budget. The arena starts at a 125-block radius by default and shrinks to 8 blocks. Natural health regeneration is disabled. Golden heads keep the golden apple's absorption and provide longer regeneration.

## Play a round

1. Join a `meetup` instance. Official `MINIGAME` instances start a countdown automatically when enough participants are online. The countdown resets if the player count falls below the threshold.
2. Use `/meetup vote` to pick one scenario from the randomly sampled ballot. You can change your vote until the countdown ends. Ties are resolved randomly among the leaders. With no votes, the server picks from the ballot at random.
3. Use `/meetup kit` to preview your gear and `/meetup reroll` to roll again once if enabled. The selected scenario can filter items or add supplies after the preview.
4. Players scatter to dry positions, with teammates spawning together. Everyone stays frozen until the arena teleports complete and the PvP countdown ends.
5. The last surviving player or side wins. Teammates who were eliminated earlier share their side's win. In the finale, players outside the configured vertical limits take damage once per second. A round ends in a draw if all remaining players die in the same tick or the finale runs out of time.

Eliminated players and late arrivals can use `/meetup spectate` to teleport to active players. The sidebar shows combat time, contenders, personal kills, and border radius. The framework publishes the kill feed and requests server recycle after reporting the result.

## Modes and hosting

Set `game.mode` to `solo`, `duos`, `teams-4`, `teams`, or `modern`. Matchmaking parties that fit the selected team size are seated together. All team modes support the shared `/team` commands. The game fills open slots and splits the roster when it would otherwise start with a single side. The `teams` alias uses four-player teams and is still reported as `teams`.

On `CUSTOM_GAME` servers, the owner or a player with `nexus.meetup.host` can use `/meetup host` to cycle the starting radius and countdown, toggle rerolls, choose a scenario or player voting, and start. `/meetup start` also starts the host countdown. Host controls lock once the countdown starts. Force start requires two online entrants and can bypass the configured automatic-start minimum.

## Configure an instance

Use the plugin's `config.yml` for defaults. Nexus server settings override matching keys.

| Keys | Purpose |
| --- | --- |
| `game.mode` | Solo, duos, teams, or modern solo |
| `meetup.kit-set` | `classic` or `modern`. Defaults to the modern pool in modern mode. |
| `meetup.min-players`, `meetup.max-players` | Automatic start threshold and participant limit, subject to server capacity |
| `meetup.countdown-seconds`, `meetup.freeze-seconds`, `meetup.scatter-timeout-seconds` | Lobby countdown, post-teleport countdown, and arena teleport timeout |
| `meetup.border-radius`, `meetup.final-radius`, `meetup.border-hold-seconds`, `meetup.border-shrink-seconds`, `meetup.finale-seconds` | Starting and final radii, shrink schedule, and finale time limit |
| `meetup.anti-camp-min-y`, `meetup.anti-camp-max-y`, `meetup.anti-camp-damage` | Allowed vertical range and damage per second during the finale |
| `meetup.voting`, `meetup.ballot-size`, `meetup.scenarios`, `meetup.reroll` | Ballot enablement, ballot size (3–5), comma-separated scenario pool, and reroll enablement |
| `meetup.no-clean-seconds`, `meetup.time-bomb-seconds` | PvP protection and loot barrel fuse durations |
| `meetup.soup-count`, `meetup.soup-heal`, `meetup.golden-head-regen-seconds` | Soup supplies, healing in health points, and golden head regeneration duration |
| `game.disconnect-grace-seconds`, `game.friendly-fire`, `game.recycle-seconds` | Game API settings for reconnect grace during combat (default 0), team PvP (default off), and delayed recycle |

Available scenarios are NoClean, Bowless, Rodless, Fireless, Soup, Absorptionless, TimeBomb, and DoubleHealth. TimeBomb transfers death loot into an exploding barrel when there is room to place one. Excess items drop normally.

In `kits.yml`, each equipment group has weighted choices with point costs. Every roll chooses one item from each group and spends the exact configured budget. Supply counts are identical for all entrants. All bow variants must share a point cost so the Bowless scenario removes the same amount of gear value from every kit.

The **Custom UHC Meetup** template includes the modern option. The modern kit pool in `kits-modern.yml` adds maces, wind charges, and Quick Charge crossbows at the same roll budget for every entrant. Bowless removes crossbows and ammunition.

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

## Build and run

Use Java 25 and run these commands from the repository root.

```sh
./gradlew :games:meetup:build --console=plain
NEXUS_GAME_TYPE=meetup ./gradlew :games:meetup:runServer
```

The build runs tests for kit weighting and budget, ballot behavior, border timing, winner detection, and spawn placement. The dev server includes NexusCore. Connect with at least two Minecraft 26.3 clients. To exercise custom hosting in the dev server, set `NEXUS_SERVER_KIND=CUSTOM_GAME` and `NEXUS_OWNER_UUID` to the host player's UUID. Standalone mode stops the dev server when the match finishes.

The simulated match tests exercise scatter, elimination, winner reporting and instance recycle for both team setting values. The shared framework supplies spawn placement, kit budgeting, voting and border timing.
