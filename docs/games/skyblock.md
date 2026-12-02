# SkyBlock

SkyBlock is one official Paper realm with many protected islands in a shared void world. It runs from the `skyblock` Persistent server template. Staff declare the realm in the chart and players use its dedicated hostname, including when an eligible join wakes a hibernated realm. [Official realms](../realms.md) · [Routing and wake](../../ARCHITECTURE.md#routing-and-wake)

```yaml
officialServers:
  skyblock-1:
    template: skyblock
    displayName: SkyBlock
    idleTimeoutSeconds: 600
```

## Play

| Command | Action |
| --- | --- |
| `/is create`, `/is home`, `/is lobby` | Generate a starter island, return to your island or visit the realm lobby. Use `/is claim` repeatedly to collect starter supplies. |
| `/is info`, `/is level`, `/is top` | See your island, the level of its standing blocks and the realm's top ten islands. |
| `/is invite PLAYER [member\|coop]`, `/is accept` | Invite an online player and accept the latest invitation. |
| `/is kick PLAYER`, `/is leave`, `/is transfer PLAYER` | Remove a resident, leave, or give ownership to a full member. Kick and transfer also accept player UUIDs. |
| `/is settings` | View the island's options. Set `visitors`, `pvp` or `mobs` to `on` or `off`, `time` to `world`, `day` or `night`, and `weather` to `world`, `clear` or `rain`. For example, use `/is settings visitors on`. Time and weather are applied to each visitor's client. |
| `/is sethome`, `/is setwarp NAME`, `/is delwarp NAME` | Owners can save safe destinations or remove a warp. |
| `/is warps`, `/is warp NAME [OWNER]`, `/is visit OWNER` | List your island's warps and visit an island or a named destination where you have access. |
| `/is reset confirm` | Abandon the current plot after the cooldown. The roster, upgrades and claimed reward history carry forward. Builds, home, warps and current block level start fresh. |

Owners manage access, settings and upgrades. Members build and claim shared progression rewards. Co-op residents build, use containers and run machines. Visitors enter only when the owner enables visits. PvP starts off and applies only between builders after the owner turns it on. The permanent landing pad stays clear. Each island's separate build boundary keeps fluid, pistons, devices and growth from extending onto another plot.

New starters follow the UTC season when created or reset. The shipped seasons have distinct surface materials and biome choices around the starter footprint. Configure the procedural layers in [config.yml](../../games/skyblock/src/main/resources/config.yml). Layout geometry and the world name identify an existing ledger and must match on restart.

### Progression and machines

- Mine the cobblestone generator on the polished andesite pad three blocks east of the permanent landing spot. The basalt pad three blocks west unlocks at generator tier two. Generator upgrades shorten the refill time. Pads refill while their island has players and their chunk is already loaded.
- Place valuable blocks to raise the current level. For example, the default configuration awards level one for ten cobblestone worth of standing blocks. Breaking standing blocks lowers the score after valuation catches up.
- Use `/is challenges` and `/is rewards` to check requirements. Append an ID to collect a one-time island award. Foundations, redstone and automation supply progression coins and items. The Coast and Bolt armor trims are level rewards.
- Use `/is upgrade [size|members|generator]` to view or buy the next tier. The owner pays from their SkyBlock balance after reaching the tier's level.
- Use hoppers to feed Crafters, copper bulbs to latch redstone signals and vanilla redstone to pace production. The realm caps hoppers, Crafters and loaded entities per island. The lag guard pauses generators, high-cost automation and new mobs under load. It leaves building and inventory retrieval available.

### Trial Islands

By default, `/is trial` opens for the first 15 minutes of each UTC hour to owners and full members of islands at level two or higher. Each qualifying island has a separate procedural tuff chamber. Defeat the Breezes as a team and collect the Ominous Trial Key delivery. Hold the key in your main hand and use it on the ominous vault to claim the window's reward. The final killer receives the key and the vault opener receives the reward. The key belongs to that island and window. The vault pays once per island in each window. Default rewards include Wind Charges for mobility, Breeze Rods and a Flow armor trim. Trial timing, entry level, opponents and loot are configurable.

## Economy and auction house

SkyBlock coins are realm-local and earned through gameplay. All purchases use SkyBlock coins. The realm does not integrate with real-money payments, network coins or gems.

| Command | Action |
| --- | --- |
| `/is balance`, `/is shop` | See your balance and material prices. |
| `/is shop sell QTY`, `/is shop buy ITEM QTY` | Sell eligible plain items from your main hand or buy from the realm shop. |
| `/is auction list [PAGE]` | Browse current player listings. Hover an item to inspect it. |
| `/is auction sell QTY PRICE`, `/is auction cancel ID` | Escrow a held stack at a fixed price or reclaim an unsold listing. |
| `/is auction buy ID PRICE`, `/is claim` | Buy at the quoted price and collect one pending item delivery at a time. |

The realm writes seller credit, buyer debit, escrow removal, the delivery and its audit row in the same ledger transaction. A duplicate purchase or cancellation sees the listing already closed. When a trade crosses into a player's Paper inventory, the ledger commits the resulting inventory and its revision before the plugin applies it. Paper saves that revision with the inventory. After a restart, the plugin replays a committed inventory revision only when Paper's saved inventory predates it. The ledger keeps the configured number of recent audit rows with epoch milliseconds, actor, optional recipient, listing ID and coin amount. A hard crash can still roll back subsequent vanilla inventory moves because Paper saves player files and world chunks separately.

## Persistence and operations

Paper owns blocks, biome data and entities. The versioned ledger lives as `nexus-skyblock.json` inside the SkyBlock dimension directory. It holds per-island state and realm-wide market state in a single file so related writes have one commit point. The writer flushes a replacement on a background thread and atomically renames it. Paper disable waits for the last ledger flush. Commands that move items or spend coins confirm after the relevant commit. The server fails closed if an initialized realm is missing its ledger or the ledger cannot be saved safely.

The template retains ten snapshots and attempts an online backup every five minutes. NexusCore flushes Paper's world and player files, then SkyBlock checkpoints its ledger and market receipts before the agent captures the local copy. A node or volume loss can roll back changes after the latest committed snapshot. Clean stop and in-pod recovery continue to use offline archives. Set an idle timeout on the official realm declaration to hibernate when empty. [Agent snapshot lifecycle](../agent.md#lifecycle)

A reset allocates a fresh cell and retires access to the previous cell. Old region data remains on disk. A new plot never reuses chunks from a retired plot. Paper loads starter and destination chunks asynchronously. The defaults use a six-chunk view distance and a three-chunk simulation distance. A bounded scan snapshots changed chunks on the main thread and counts standing blocks and machines on background workers. Changes to configured block values are reflected immediately for already tracked materials and when affected chunks next load for newly tracked materials.

## Session stats

SkyBlock uses NexusCore's `SessionReporter` with the template's explicit `session-results` opt-in. The collector batches increments by UTC minute, subject to proxy-presence admission and the platform's caps. Partial and unacknowledged windows are journaled and replayed within the normal admission window. [Session result contract](../realms.md#reporting-session-stats)

| Key | Authoritative event |
| --- | --- |
| `blocks_placed` | The server accepts a player's block placement inside a buildable island. |
| `skyblock_island_level` | A valuation tied to a member's build action surpasses that island's previously reported high-water mark. Use `/is level` for current level, which can decrease. |
| `challenges_completed` | The realm commits a one-time challenge claim. |
| `games_played` | A player's first recorded SkyBlock gameplay event of a UTC hour on the running realm. |

Session results feed platform stats. SkyBlock shop balances, items and upgrade eligibility use the local ledger. Network name presentation and cosmetic visibility follow the NexusCore identity and NexusCosmetics services. SkyBlock calls the objective, projectile, kill and death cosmetic hooks.

## Verification

```sh
./gradlew :games:skyblock:build
python3 tools/bots/skyblock_fixture.py --built-plugins
```

The bot fixture uses prebuilt NexusCore and SkyBlock jars and the bot distribution. It drives two protocol clients through island creation, ten block placements, a member invitation, a challenge and an escrowed auction purchase. It sends Paper a clean console stop and reconnects both clients to the same data directory to verify membership, level, balances and one-time item delivery. Reports are in `tools/bots/build/reports/e2e/skyblock/`.

To exercise the periodic path with a prebuilt agent and a local S3rver installation, run:

```sh
python3 tools/bots/skyblock_snapshot_fixture.py --agent /path/to/nexus-agent --s3rver /path/to/s3rver
```

The agent runs locally with a managed Paper heartbeat and uploads to the loopback S3 emulator. Two direct offline clients complete an auction and remain connected while the agent commits a periodic snapshot. The fixture restores that archive into a fresh directory and checks balances, inventory delivery, membership and island blocks with the wake scenario. Reports are in `tools/bots/build/reports/e2e/skyblock-snapshot/`.

## Promotion candidates

- A shared Paper inventory settlement and replay API for persistent-mode escrow and durable reward deliveries.
- NexusCosmetics slots for visual-only island arrival particles and lobby markers. Island theme cosmetics should use overlays or displays and leave block materials, biome rules and level values intact.
