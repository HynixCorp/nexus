# Prison

Join a persistent Prison realm, dig in mine A with the bound diamond pickaxe, and use `/prison sell` to turn the ore in your backpack into Prison credits. Use `/prison rankup` to unlock the next shaft and `/prison mine` to travel there. `/prison status` shows your rank, prestige, credits, backpack, exact block count and sessions.

## Mines and the exchange

| Command | Effect |
| --- | --- |
| `/prison mine [A-Z]` | Visit your current rank or a previously unlocked rank. Each shaft has a configurable weighted palette. Every 28 days the seasonal mix rotates among fresh copper, weathered copper, tuff and resin. |
| `/prison trial` | From rank D, enter a shared tuff and copper shaft guarded by a Breeze. Defeat the guardian to drop an ominous trial key. Take the key to the ominous vault on the far corner of the ledge for native trial loot. The vault keeps its vanilla per-player reward history across refills. |
| `/prison sell`, `/prison autosell` | Sell the entire backpack or toggle immediate sale of newly mined ore. Autosell applies your earned multiplier. |
| `/prison upgrade [efficiency\|fortune\|wind\|multiplier\|backpack]` | Inspect prices or buy one level. Efficiency speeds the pick, Fortune increases ore yield and Wind Burst launches a wind charge on a bounded proc. A backpack level adds the starting capacity. |
| `/prison pick` | Refresh your own pick or replace a missing one. |
| `/prison cell buy`, `/prison cell` | Buy a deed with Prison credits and visit your own A-tier shaft. Only its owner can mine there. |
| `/prison market [browse PAGE]` | Browse eight fixed-price listings per page. `market list QUANTITY TOTAL_PRICE` escrows ore from your backpack. `market buy ID` pays the seller and delivers the ore. `market cancel ID` returns your unsold ore. Buyers and sellers can disconnect between operations. |
| `/prison prestige confirm` | At Z, return to A, clearing credits, bag, deed and upgrades. Cancel open listings first. Each prestige grants a permanent numbered chat tag. Lifetime stats survive. |
| `/prison top prestiges`, `/prison top blocks_mined` | Read the all-time Prison progression leaderboard. Standalone play, an unavailable service or an empty network board shows a labeled realm ranking with exact local counts. |

The first rank-up costs 100 credits. Each subsequent step costs 100 times the current one-based rank. A rank-R block yields R ore units times one plus the Fortune level, up to the backpack's available room. A full backpack leaves the block intact. Sales pay five credits per unit with another 20 percent per multiplier level, rounded down per sale. Each upgrade costs 250 times its new level, with a cap of five. A private deed costs 4,000 credits.

## Configuration and persistence

Install NexusCore, NexusPrison and optionally NexusCosmetics on Paper 26.3. Build with `./gradlew :games:prison:build`. The chart's `prison` template uses Snapshot persistence. Declare an official instance through [official realms](../realms.md).

Edit `plugins/NexusPrison/config.yml` and restart to apply. Integer rules also accept server setting overrides such as `prison.economy.rank-base` or `prison.mine.blocks-per-tick`. The rank list contains 26 rows, A first. Repeated materials weight the distribution. Width, depth and height define the permanent location of the shafts. Choose these before opening a realm.

A shaft is generated on first visit in an asynchronously requested chunk. By default its 10×10×6 mining volume resets after eight minutes of server ticks or 60 percent depletion. The reset sends occupants to the rim, closes mining, and round-robins block writes across shafts. The global default ceiling is 96 blocks and 1.2 ms per tick, checked between block writes. Idle shafts release their chunk tickets. Wind Burst has separate player and server cooldowns. The game calls NexusCore's projectile, death and objective cosmetic hooks, and composes prestige tags with the existing identity chat renderer.

The ledger lives at `plugins/NexusPrison/realm.json`. Schema 2 adds deeds, escrow and completed sales to v1 player records. A sale's buyer, seller, lot ID, quantity, total price and timestamp are committed in the same file as both balances and the backpack transfer. The exchange uses virtual backpack ore and realm credits, so player inventory files do not participate. The Paper thread serializes game transactions and captures changed records. A single worker flushes a complete replacement file and atomically renames it. The default checkpoint interval is 40 ticks. An orderly stop flushes the latest revision before the agent takes its final snapshot. An abrupt loss can roll back to the last durable checkpoint or, for loss of the storage volume, to the platform's last snapshot. A future schema or unreadable ledger locks gameplay for inspection.

Autosell also watches slot zero of `prison.autosell` through PaperPreferences. It keeps a realm copy for standalone play or deployments without that namespace grant. The preference document is UTF-8 `true` or `false`.

## Session stats and cosmetics

| Session reporter key | Increment |
| --- | --- |
| `blocks_mined` | One per 100 accepted block breaks, across logins. Fortune and rank affect ore yield only. Realm status and the local leaderboard display individual blocks. The network board is labeled in hundreds. |
| `prestiges` | One per confirmed prestige reset. |
| `rankups` | One per purchased rank step. |
| `active_sessions` | One when the first successful mine action after three continuous minutes online falls in a UTC hour that has yet to receive credit. Configure the minimum with `session-minutes`. Progression records qualified sessions as `games_played`. |

The shared reporter batches UTC minutes, verifies presence on eligible official workloads and enforces window caps. Partial and unacknowledged windows are journaled and replayed within the normal admission window. The stock Prison template opts into session reporting. Admission also requires an official workload and sufficient proxy-observed presence. [Realm contract](../realms.md)

Ranks, deeds, prestige, upgrades, multipliers and Prison credits are earned inside the realm. There is no conversion from network coins, gems or payments. Catalog requests are alternate pickaxe appearances and prestige-tag colors. Existing projectile trails can decorate Wind Burst through the cosmetics hook.

The template attempts an online backup every five minutes. Prison drains its ledger changes through the serial writer before the agent captures Paper files and the ledger together. [Agent snapshot lifecycle](../agent.md#lifecycle)

## Verification

Run `./gradlew :games:prison:build` for the Paper and ledger tests. Run `python3 tools/bots/prison_fixture.py --built-plugins` with prebuilt NexusCore and Prison shadow jars for the two-client scenario. It starts Paper twice on the same world, uses accelerated prices, and checks mining, resets, escrow, progression, private and trial mine travel, prestige, and persisted balances and session counts after reconnect. Reports are written under `tools/bots/build/reports/e2e/prison/`.
