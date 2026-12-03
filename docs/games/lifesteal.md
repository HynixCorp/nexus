# Lifesteal SMP

One snapshot-backed Paper realm hosts one season. A new player starts with ten hearts. A PvP death costs one heart (two maximum-health points). An eligible killer gains one up to twenty. At zero, the player becomes a spectator on respawn. Set `hearts.elimination: exile` to deny admission until another player revives them. Natural deaths count as deaths and default to zero heart loss.

## Playing

| Action | How it works |
| --- | --- |
| Check the season | `/lifesteal status` shows UTC dates, phase and hearts. `/lifesteal stats [name]` includes all seven counters. |
| Craft a heart | At a crafting table, surround a Totem of Undying with gold blocks on the sides and diamond blocks in the corners. Right-click the Heart Crystal. At the cap it stays in your inventory. |
| Revive someone | Craft a Revival Totem from diamonds in the corners, netherite ingots above and below a Totem of Undying, and nether stars to its left and right. Hold it in your main hand and run `/lifesteal revive <name>`. The target can be offline. Revival restores three hearts by default and returns the player to spawn. |
| Stake a claim | Left-click and right-click opposite block corners with a golden hoe, then run `/lifesteal claim`. Both corners are inclusive and must be in the same world. The default limit is two cuboids per player, each at most 64 blocks on each axis. Claims cannot overlap one another or spawn. |
| Share land | Stand in your claim to run `/lifesteal trust <name>`, `untrust <name>` or `unclaim` under the same command. The default allows three trusted players per claim. A target must have joined the realm. |
| Hunt bounties | `/lifesteal bounty <name> <amount>` escrows ordinary diamonds from inventory on a living player. `/lifesteal board` shows the twenty largest bounties. The first eligible kill takes the entire escrow, including when the killer is at the heart cap. `/lifesteal collect` withdraws up to a stack. Excess stays in the ledger. |
| Read the standings | `/lifesteal hall` lists the top ten by credited eliminations, credited kills, then hearts. UUID breaks ties. Closing the season freezes the full ranking. |

Claims protect building, containers, player block interactions and buckets. Explosions leave claimed blocks intact. Fluids, pistons, hoppers and directed dispensers cannot cross a claim boundary. PvP continues inside claims. By default the spawn radius is 32 blocks and new players receive 30 minutes of mutual PvP protection. Use `/lifesteal rules` for the realm's alliance policy. Staged kills are prohibited. The trust limit is enforced per claim. Staff adjudicate informal alliances.

A repeat kill within 24 hours suppresses credit in either direction for the pair. Same-address pairs and configured linked UUID groups also earn zero hearts, kills and bounty credit. The victim still loses a heart. Same-address checks use the forwarded connection address in memory. Shared households can match, and unrelated addresses alone cannot identify alternate accounts. Set the policy for the realm in `protection`.

Both players receive a 30-second tag on damaging PvP hits. Disconnecting while tagged leaves a killable mannequin with the player's current health and a ticket for its chunk. Rejoining removes the body and carries its remaining damage back to the player. Killing the body settles the victim's heart loss once, including when the victim is offline. The combat body represents the heart stake. Inventory stays in player data and the mannequin drops no duplicate equipment. Bodies expire with their tag and clear on a clean shutdown.

Mace melee damage defaults to a 16-point base damage cap. Zero disables the cap. The wind-charge cooldown defaults to 40 ticks. Four procedural underground trial rooms, ten chunks from the original spawn along the cardinal axes, contain Breeze trial spawners, normal vaults and ominous vaults. The shipped recipes, mob, offsets, elevation, border steps, timings, claim limits and team policy are in the module configuration. The cosmetics plugin renders deaths and heart gains through NexusCore's hooks. All gameplay items, hearts, protection and revives come exclusively from play. The plugin has no store or wallet integration.

## Operating a season

The Lifesteal template packages NexusCore, Lifesteal and NexusCosmetics and retains ten snapshots, with an online attempt every five minutes. Declare each season under the chart's `officialServers` map. For example:

```yaml
officialServers:
  lifesteal-frontier:
    template: lifesteal
    displayName: Frontier Lifesteal
    settings:
      lifesteal.season.id: frontier
      lifesteal.season.starts: "2027-01-01T00:00:00Z"
      lifesteal.season.ends: "2027-04-01T00:00:00Z"
      lifesteal.hearts.elimination: spectator
```

An empty start defaults to first creation. An empty end uses the configured duration (90 days). The store pins dates on creation. The overworld border expands from 2,048 blocks in diameter to 4,096 on day 7 and 8,192 on day 30. Wake computes the current step from elapsed UTC time. Before the start and after the end, visitors spectate. On first wake after the end, the server seals the standings before admitting players.

The plugin stores UUID-keyed hearts, cooldown deadlines, bounty escrow, unpaid winnings, trust lists, stats and standings in `plugins/NexusLifesteal/season.json`. Crafted hearts, bounty deposits, bounty collections and revivals commit the new inventory slots and receipt with the ledger change before applying them in Paper. The player's inventory is temporarily held while the ledger writes. Paper then saves the slots and receipt together. If the player has disconnected or a snapshot contains older player data, join applies the stored slots once. Close other inventories and clear the cursor before starting an exchange.

The writer coalesces snapshots, forces temporary file contents, and atomically renames within the data directory. Before an online capture the store checkpoints the current season after Paper has flushed. Clean shutdown drains the writer before the offline archive. Schema 1 migrates its ledger to schema 2 with chamber placement receipts. An unsupported schema, an unreadable ledger or a different configured season ID closes admission. The agent's committed world snapshot is the recovery boundary after losing the pod or node. Live combat tags and NPCs expire with the server process.

To start the next season, close the first season on its configured date, allow its clean snapshot to complete, and retain the old server ID and storage prefix for its hall of fame. Declare a new realm key with a fresh season ID and dates. It receives a new world, inventory, ledger and storage prefix. Changing the ID in an existing realm stops admission. Restore its original ID to reopen it. The platform's realm guide covers retaining and retiring archives. [Official realms](../realms.md)

## Progression and verification

The server submits positive event deltas through NexusCore's `SessionReporter` for `kills`, `deaths`, `hearts_gained`, `hearts_lost`, `eliminations` and `revives`. The local `games_played` counter tracks active-season joins for realm stats. Revives credit the reviver and the target's restored hearts. Initial hearts are starting capital. Kills and eliminations use the anti-farming rules above. The local hall is authoritative for this realm. On an opted-in official realm, query the progression season stat board for game `lifesteal` and a key such as `eliminations`. Use matching network season dates to compare periods. The network applies its normal presence and minute limits. An offline victim may only receive the local delta. The session stream supports stats and leaderboards. [Session result contract](../realms.md#reporting-session-stats)

Run `./gradlew :games:lifesteal:build` for rule, combat body and MockBukkit persistence tests. With the bot distribution and shaded NexusCore and Lifesteal jars built, run `python3 tools/bots/lifesteal_fixture.py` for the two-client fight, revival and restart. The loopback fixture accelerates hearts and disables shared-address, newbie and spawn protection for its two test clients. It writes per-phase JSON and Paper logs under `tools/bots/build/reports/e2e/lifesteal/`.
