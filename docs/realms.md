# Official realms and continuous games

Use the chart's `officialServers` map for fixed, public servers that the network operates. SkyBlock, Prison and Lifesteal use snapshot-backed Persistent templates. KitPvP can use a fixed server or its existing public Minigame fleet. The map starts empty and the development examples are disabled.

```yaml
officialServers:
  skyblock-1:
    template: skyblock
    displayName: SkyBlock
    memoryMB: 3072
```

The map key reserves the dedicated hostname and identifies the realm across upgrades. The control plane creates the server through its normal server creation path. It assigns a storage-safe server ID once, keeps the original snapshot prefix, and reconciles the display name, memory and settings. Settings use the template's declared options and string values. A realm's template is fixed after creation.

The default idle timeout is zero. Set `idleTimeoutSeconds` to a positive value to allow idle hibernation of a Persistent realm. Use `nexusctl realms list` to find the fixed servers and `nexusctl realms status <name-or-server-id>` to inspect one.

Removing a map entry or setting `enabled: false` leaves the server and its world in place. To retire a realm and purge its snapshots, set `delete: true` and `expectedServerId` to the ID printed by `nexusctl realms status`. Keep that declaration until the retirement completes and then remove it. Recreating a deleted realm provisions a new server ID and world. The list and status commands read the server directory.

## Reporting session stats

In the game plugin's `onEnable`, call `SessionReporter.start(this)` once and retain the reporter. The class is `us.jcedeno.nexus.core.status.SessionReporter` in NexusCore. From the server thread, call `reporter.add(playerUuid, "kills", 1)` after a game-authoritative event. Use positive counter increments with existing game stat keys. No extra plugin dependency is needed beyond NexusCore. Standalone development accepts the calls without sending stats.

The helper batches UTC minutes, waits five seconds for proxy presence updates, and retries the same immutable batch through the local agent until acknowledged or two minutes past the window end. It keeps pending batches in memory. Server shutdown can lose unacknowledged and partial windows.

The control plane binds each report to the current server credential and requires the template annotation `nexus.jcedeno.us/session-results: enabled`. Admission requires at least 15 seconds of continuous proxy-observed presence on that backend during the reported minute. Nexus accepts at most one credit per player, game and minute across all shards. Each player may submit up to 32 keys, 64 increments per key and 256 total increments per minute. Session results feed player stats and leaderboards. Match-based rewards, ratings and quests continue to use the verified match stream.
