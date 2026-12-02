# Official realms and continuous games

Use the chart's `officialServers` map for fixed, public servers that the network operates. SkyBlock, Prison and Lifesteal use snapshot-backed Persistent templates. KitPvP can use a fixed server or its existing public Minigame fleet. The map starts empty and the development examples are disabled.

```yaml
officialServers:
  skyblock-1:
    template: skyblock
    displayName: SkyBlock
    memoryMB: 3072
```

The map key reserves the dedicated hostname and identifies the realm across upgrades. The control-plane leader creates the server through the normal server creation path. It assigns a storage-safe server ID once, keeps the original snapshot prefix, and reconciles display name, memory and settings. Settings use the template's declared options and string values. A realm's template is fixed after creation. The lobby's public directory shows the realm and its player count.

SkyBlock, Prison and Lifesteal attempt a coordinated online backup every five minutes. Change `persistence.backupIntervalSeconds` on the template to adjust the default. An existing realm with an explicit override keeps it. To enable online backups for a SkyBlock realm created with an explicit zero, set its MinecraftServer `spec.persistence.backupIntervalSeconds` to 300 after staging the compatible runtime. Recovery uses the latest committed archive. An interrupted or timed-out attempt leaves the previous restore point current. [Agent snapshot lifecycle](agent.md#lifecycle)

The default idle timeout is zero. Set `idleTimeoutSeconds` to a positive value to allow idle hibernation of a Persistent realm. Runtime changes such as a memory update apply when the operator can safely replace the pod. If a Persistent realm's Kubernetes resource disappears, the control plane keeps the server ID and requires a saved world before the replacement pod can boot. Use `nexusctl realms list` to find the fixed servers and `nexusctl realms status <name-or-server-id>` to inspect one.

Removing a map entry or setting `enabled: false` leaves the server and its world in place. To retire a realm and purge its snapshots, set `delete: true` and `expectedServerId` to the ID printed by `nexusctl realms status`. Keep that declaration until the retirement completes and then remove it. Recreating a deleted realm provisions a new server ID and world. The list and status commands read the server directory. Self-hosted control-plane deployments can supply the same map as JSON in `NEXUS_OFFICIAL_SERVERS`.

When `auth.gameServerReads` is enabled, official Persistent realms can read loadouts, roles, progression and the permitted preferences of players currently on that server according to the proxy. Game preference namespaces follow the realm's game, for example `prison.hotbar`. Player-owned worlds remain excluded from the private game-read grant.

## Reporting session stats

In the game plugin's `onEnable`, call `SessionReporter.start(this)` once and retain the reporter. The class is `us.jcedeno.nexus.core.status.SessionReporter` in NexusCore. From the server thread, call `reporter.add(playerUuid, "kills", 1)` after a game-authoritative event. Use positive counter increments with existing game stat keys. No extra plugin dependency is needed beyond NexusCore. Standalone development accepts the calls without sending stats.

The helper batches UTC minutes and waits five seconds for proxy presence updates. It retries transient failures with the same immutable batch through the local agent for up to two minutes after the window ends. The game plugin's data folder holds an atomic `session-results.bin` journal. The reporter checkpoints it about once a second, on plugin disable and during a coordinated snapshot. After a restart or restore it merges still-current partial windows under the original caps and resubmits recent unacknowledged windows with their original minute and payload. A crash can lose updates made after the last completed journal write. The reporter removes expired windows and drops windows that admission rejects as too old or already recorded with a different payload. Verified presence still applies to a replay.

The control plane binds each report to the current server credential and requires the template annotation `nexus.jcedeno.us/session-results: enabled`. Admission requires at least 15 seconds of continuous proxy-observed presence on that backend during the reported minute. A batch can include up to 256 players. Nexus accepts at most one credit per player, game and minute across all shards. Each player may submit up to 32 keys, 64 increments per key and 256 total increments per minute.

Admission commits the player-stat deltas, receipt and publication together in the control-plane store. The leader signs the queued payload and publishes it to `nexus.session.verified.<server-id>`, then removes it after JetStream confirms it. Progression and economy verify the signature and deduplicate independently.

Use `GetProgressionLeaderboard` with the game and stat key for cross-realm boards. Admitted stats feed those boards and matching achievements. XP, quests and battle-pass progress require at least 45 seconds of observed presence in the window and any higher game or mode minimum. Session results count at most one `games_played` per window and eight per player per UTC day across modes. Prison uses its activity-qualified `active_sessions` counter for that credit. Economy applies the configured game's participation amount when the player meets its time minimum, sharing the existing daily coin cap. Configure `economy.config.matchRewards.<game>` to enable a direct participation payout for that game. Match wins, streaks, tournaments and Elo use the match stream.
