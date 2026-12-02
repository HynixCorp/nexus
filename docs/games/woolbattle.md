# Wool Battle

Four teams start on separate floating islands with a small neutral island in the middle. Use shears on the wall behind your team's spawn to collect four blocks of team wool. The wall grows back in three seconds. Team wool is the building resource. Shears also cut player-built wool bridges, which yield no drops.

Use a knockback stick, bow or wind charges to send opponents into the void. The kit replenishes arrows and wind charges. Falls cost one life and send you back to your island with your gear and wool. The last team with lives remaining wins. A 15-minute timeout or simultaneous elimination of the last teams ends in a draw. A disconnect holds your place for 20 seconds. If that expires, your remaining lives are forfeited. Eliminated players and late arrivals can use `/spec` to watch.

## Free perks

Use `/woolbattle perk` to see the choices. Select one with `/woolbattle perk <id>` before the match. The selection uses the `woolbattle.perk` network preference, slot 0. Double Jump is the default.

| ID | Ability | Default cooldown |
| --- | --- | --- |
| `double-jump` | Press jump again after leaving the ground to boost upward and forward. Land to regain the ability. | 6 seconds |
| `grapple` | Cast the fishing rod at terrain and reel the hook in to pull yourself toward it. | 8 seconds |
| `rescue` | Use the feather while falling below the islands to create a safety platform for five seconds. Usable once per life. | 12 seconds |
| `launcher` | Launch wind charges faster and replenish them more often. | 5 seconds between charges |

## Queue and hosting

The `woolbattle-teams` fleet supports up to 16 players and starts with at least eight by default. Use `/team` to invite teammates. Proxy assignments and local invitations are considered when seating players. The game keeps groups together where they fit across the occupied islands, prioritizing queued parties.

**Custom Wool Battle** requires Plus and defaults to Private. Hosts can set lives per player from one to ten, and use `/woolbattle host start` and `/woolbattle host cancel`. The owner and players with `nexus.woolbattle.host` can run those commands. A hosted game can start with two players. A match uses a disposable arena. The result pipeline flushes the match report and recycles the server after the short victory phase.

## Configuration

Server settings override the bundled `plugins/NexusWoolBattle/config.yml`. The mode is `teams`.

| Settings | Purpose |
| --- | --- |
| `game.min-players`, `game.max-players`, `teams.size` | Start threshold, total seats and per-team cap. |
| `game.countdown-seconds`, `game.disconnect-grace-seconds`, `game.kill-credit-seconds`, `game.recycle-seconds` | Lobby countdown, reconnect grace, hit-credit window and victory duration. |
| `woolbattle.lives`, `woolbattle.match-seconds`, `woolbattle.spawn-protection-seconds` | Lives per player, time limit and respawn protection. |
| `woolbattle.arena.*` | Island spacing and radius, floor, build height and fall depth. |
| `woolbattle.shearing.*`, `woolbattle.kit.*`, `woolbattle.perks.*` | Wool yield and regrowth, weapon timing and strength, and perk cooldowns. |

## Results

The shared Game API submits `game_type=woolbattle` and `mode=teams`. Economy and progression consume admitted match reports through the platform. Hosted games use the platform's custom-match reward policy. The game calls the cosmetic hooks for knockouts, deaths, projectiles and victory.

| Stat | Meaning |
| --- | --- |
| `games_played` | One per match starter. |
| `wins`, `losses` | One for each member of the winning or losing teams. No win or loss on a draw. |
| `kills` | Knockouts credited to the most recent opponent in the shared hit-credit window. |
| `deaths` | Lives ended by a fall, plus one elimination for an expired disconnect. |
| `assists` | Other distinct opponents within the hit-credit window. |
| `wool_sheared` | Wool blocks added to the player's inventory from their team's wall. |
| `lives_lost` | Lives spent by falls and lives forfeited when a disconnect expires. |

## Verification

Run `./gradlew :games:woolbattle:build --console=plain` with Java 25. Run `python3 tools/bots/woolbattle_fixture.py --built-plugins` with the Paper plugin jars built. Four headless clients start a hosted match, harvest wool, follow actual stick impulses into the void, observe life counts and elimination, and require the winner and clean Paper recycle.
