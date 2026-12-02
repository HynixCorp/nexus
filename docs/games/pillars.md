# Pillars

In the solo queue, 2–12 players spawn on separate quartz-topped bedrock pillars above the void. Everyone starts with eight concrete blocks. Bridge to rivals, use the items delivered every three seconds and knock opponents off. The last survivor wins. If the last players fall on the same game tick, the match is a draw. The eight-minute time limit also ends in a draw when several players survive.

The arena spreads smaller rosters around the ring. Its foundations are protected. Player-placed bridges can be broken. Falling below the pillar bases, dying, disconnecting or remaining inactive for 90 seconds eliminates a player. Eliminated players and late arrivals can watch from above the ring and use the shared spectator menu. A warning precedes the inactivity deadline. A match result starts a five-second celebration and recycle. Each replacement server builds a fresh disposable world.

## Deliveries and modifiers

Each delivery samples a weighted item pool independently for each survivor. A full inventory drops overflow at the player's feet. All draws are free. Rotation samples one entry from the configured list per match. A hosted game can also pin one of the following rules.

| Modifier | Effect |
| --- | --- |
| Classic | Standard gravity and one draw per delivery. |
| Low Gravity | Reduced player gravity for the duration of the match. |
| Double Items | Two independent draws on every delivery tick. |
| Only Blocks | Samples block items using their original relative weights. |
| Mace Madness | Everyone starts with a mace and four wind charges in addition to building blocks. |

Operators can edit ring size, adjacent pillar spacing, height, timers, starting supplies, rotation entries and item weights in the plugin's `config.yml`. The `pillars.items` keys are Bukkit materials with a positive `weight`, optional stack `amount` and an optional base `potion` for potion items. Include at least one block. Set the optional server setting `pillars.seed` to a signed 64-bit integer to replay a draw sequence with the same roster order and settings.

## Hosting and preferences

The on-demand fleet uses the `pillars` template and `solo` mode. **Custom Pillars** uses `pillars-custom`, defaults to private visibility and requires the Plus plan or above. The owner or a player with `nexus.pillars.host` can use `/pillars host start` and `/pillars host cancel`. Parties arriving through matchmaking get a bounded window for the rest of their roster to join. Party members compete individually.

Use `/pillars alerts on` or `/pillars alerts off` to control the item delivery action bar. Managed servers store this in slot zero of `pillars.drop-alerts`. Standalone servers use player persistent data. NexusCore supplies chat and tab identity. The game invokes the kill, death, projectile and victory cosmetic hooks.

## Stats and verification

| Stat | Increment |
| --- | --- |
| `games_played` | Once for each player at match start. |
| `wins` | Once for the sole survivor. |
| `kills` | Once for an elimination credited to a recent attacker. |
| `deaths` | Once per eliminated participant. |
| `void_kills` | Once for a credited kill when the victim falls into the void. |
| `items_received` | Once per delivered stack, including overflow. Starting supplies do not count. |

The game submits its result through the shared session. Verified results feed network economy and progression consumers. The plugin does not sell or award currency.

Run `./gradlew :games:pillars:build` for the plugin and MockBukkit tests. Run `python3 tools/bots/local.py pillars` for the two-client Paper scenario. It checks the seeded first delivery in both inventories, walks one client off its pillar, and waits for the survivor announcement, reported roster and recycle.
