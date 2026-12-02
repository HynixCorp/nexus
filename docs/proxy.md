# NexusProxy

NexusProxy runs on Velocity 4.3.1 with Java 25. It maps the hostname in a Minecraft handshake to a Nexus server, keeps dynamic backend addresses current and receives network-wide transfers and messages.

## Install and run

From the repository root, run `./gradlew :proxy:velocity:build --console=plain`. This runs the routing and registry tests and produces `proxy/velocity/build/libs/nexus-proxy-<version>-all.jar`. Install the shaded JAR in Velocity's `plugins/` directory. For a local proxy, use `./gradlew :proxy:velocity:runVelocity`. The run directory is `proxy/velocity/run/`.

To include the two-proxy JetStream ownership test, set `NEXUS_TEST_NATS_SERVER` to the absolute path of a local `nats-server` executable before building. The test starts its own authenticated loopback broker.

Point both `play.example.com` and `*.play.example.com` at the proxies. Point verified custom domains at that endpoint too. Each proxy needs access to the control plane, NATS and the game pods' Minecraft ports. Provision the JetStream buckets `nexus_servers` (30-second TTL) and `nexus_players` (60-second TTL). Run at least one READY lobby for wake-on-join.

Merge these entries into the corresponding sections of the generated `velocity.toml`. Set `servers.try` to an ordered list of separately configured emergency lobbies if your deployment has them. Reserve dynamic server IDs for the registry.

```toml
online-mode = true
player-info-forwarding-mode = "modern"
forwarding-secret-file = "forwarding.secret"
ping-passthrough = "DISABLED"

[servers]
try = []

[advanced]
bungee-plugin-message-channel = true
failover-on-unexpected-server-disconnect = true
```

Put the value of the deployment's `NEXUS_VELOCITY_SECRET` in `forwarding.secret`. On Paper, set `server.properties`'s `online-mode=false`, enable `proxies.velocity.enabled` in `config/paper-global.yml`, set `proxies.velocity.online-mode=true` and use the same secret for `proxies.velocity.secret`. Set `settings.bungeecord=false` in `spigot.yml`. The lobby writes two UTF strings, `Connect` and the stable server ID, to the `BungeeCord` plugin channel. Velocity handles this channel while modern forwarding authenticates the backend connection. [Velocity configuration](https://docs.papermc.io/velocity/configuration/) · [Paper modern forwarding setup](https://docs.papermc.io/velocity/player-information-forwarding/)

## Plugin configuration

On first launch, the plugin installs `plugins/nexus-proxy/config.yml` and `plugins/nexus-proxy/lang/en_US.yml`. Environment variables override file values. Derive the environment name by uppercasing the key, replacing hyphens with underscores and prefixing `NEXUS_`. For example, `controlplane-url` uses `NEXUS_CONTROLPLANE_URL`.

| Key | Default | Purpose |
| --- | --- | --- |
| `proxy-id` | Pod hostname (`HOSTNAME`), then `velocity` | Unique proxy identity for profiles and player locations |
| `play-domains` | `play.localhost` | Comma-separated network entry hostnames. The first expands a slug for `/join`. The chart's `NEXUS_PLAY_DOMAIN` also works. |
| `controlplane-url` | `http://127.0.0.1:8080` | Connect API base URL |
| `token` | empty | Proxy-role bearer token with subject `proxy:<proxy-id>` |
| `nats-url` | `nats://127.0.0.1:4222` | NATS endpoint or comma-separated endpoints with the same role credentials. Use the proxy role in URL userinfo and percent-encode reserved characters. |
| `lobby-fleet`, `lobby-game` | `lobby`, `lobby` | Preferred fleet and game type |
| `soft-capacity` | 80 | Maximum occupancy threshold for lobby selection. A lobby at this count is skipped. |
| `reconcile-seconds` | 30 | Full registry refresh |
| `location-refresh-seconds` | 20 | KV refresh interval, from 1 to 59 seconds |
| `ping-cache-seconds`, `login-cache-seconds` | 5, 2 | Per-host status cache and per-player READY authorization cache |
| `wake-timeout-seconds`, `wake-estimate-seconds` | 120, 30 | Maximum wait and fallback ETA when ResolveHost omits one |
| `metrics-bind`, `metrics-port` | `0.0.0.0`, 9090 | Prometheus listener. Port 0 disables it. |
| `roles-enabled` | `true` | Grant each player's [network role](roles.md) permission bundle. Restart to change. |
| `roles-refresh-seconds` | 60 | Interval, from 5 to 3600 seconds, at which every online player's roles are re-read |

The control plane verifies the proxy ID on TouchProfile. Give each replica a token matching its configured ID. A single token with a fixed proxy subject cannot cover multiple pod names.

`/nexusproxy reload` rereads routing settings, timing, caches, MiniMessage translations and the `roles.json` role override. Restart Velocity to change service connections, proxy identity or the metrics listener. An invalid or restart-only change leaves the previous configuration active.

## Routing and recovery

Bare IPs and configured network entry hostnames bypass ResolveHost on both ping and login. A dedicated or custom hostname uses separate ping and authenticated login lookups. Concurrent lookups share an RPC only for the same cache key. Lifecycle events invalidate cached replies. ResolveHost denials display the supplied MiniMessage reason. A denied login disconnects. A denied in-session `/join` leaves the current backend connected.

The status response uses the target's MOTD and network-wide heartbeat counts. A hibernated target shows the sleeping message. A starting target shows its ETA. The control plane decides whether a ping can wake the server. On login to a waking server, the proxy sends the player to a lobby, displays the phase and estimated progress and transfers once the server is READY. Timeouts show the retry command. A login with no available waiting lobby receives the ETA and disconnects.

The proxy waits for broker confirmation of its lifecycle, assignment, player-message, broadcast and party subscriptions before opening routing and matchmaking. During broker startup, login attempts receive an availability message. The proxy takes a paginated READY/DRAINING snapshot after initial subscription, after resubscription and periodically. A failed page leaves the previous registry intact. Draining servers keep connected players and stop accepting new transfers. An occupied registration can outlive an absent snapshot entry until the endpoint empties or a lifecycle event confirms the pod is gone.

Lobby selection prefers the least occupied READY lobby in the configured fleet and game below soft capacity. Fallback order is other READY lobbies below the same soft capacity, READY limbo with room, then the static `servers.try` list. A heartbeat with zero open slots excludes a server. When its heartbeat expires the proxy uses the server's catalog counts. After a kick, the proxy skips backends already tried for that connection attempt.

Every backend transfer to a Persistent or CustomGame server checks GetServer, including when the local directory still lists the world as public. Concurrent transfers share metadata for up to 250 ms, with lifecycle events invalidating it immediately. Each player is checked separately against the returned roster. Public official fleet transfers use the local ready registry.

The proxy resolves assignment and warp server IDs through GetServer. Each local player must qualify under the returned visibility and membership policy, and the destination must be READY with a usable catalog address. The assignment's address is ignored. A newer assignment, warp, `/join` or `/hub` supersedes pending routing lookups for that login. Replayed tickets can retry a failed move while it is still the current choice.

A successful matchmaking transfer sends a binary `MatchAssignment` on the reserved `nexus:assignment` channel to the player's private, modern-forwarded Paper connection. The message contains the ticket ID, backend ID, game, mode, full party roster and an increasing sequence. Each ticket represents one party, which games can treat as a team candidate. Each named member receives their own delivery. Velocity handles client-originated packets on this channel without forwarding them. Games using `MatchAssignments.listen` verify the recipient, target identity and mode and discard stale deliveries on the same backend connection. Upgrade the control plane, proxy and game together for party delivery. [Matchmaking flow](architecture/matchmaking.md)

Login touches the player profile and claims `nexus_players`. Each backend switch schedules an immediate KV write so the matchmaker can confirm arrival. Periodic refreshes keep the entry alive. Proxies order sessions by login timestamp and use the session ID as a tie-breaker, so proxy clocks should be synchronized. Each write compares the observed KV revision. Disconnect writes a conditional KV delete marker that retains the ownership token until expiry. Existing records without session fields are accepted during upgrade. Targeted chat and server-scoped broadcasts continue to use NATS.

## Network roles

NexusProxy grants each player the permission bundle of their [network roles](roles.md), so staff commands such as `/ban` and `/find` follow the roles on the player's profile.

- At `PermissionsSetupEvent`, with the lowest listener priority, the plugin wraps the permission function installed before it. The wrapper returns TRUE for nodes in the player's bundle and asks the previous function, such as LuckPerms or Velocity's default, about every other node. Roles never remove a permission.
- Roles arrive with the login's `TouchProfile` reply. When the reply fails, the proxy reads them with `GetPlayerRoles`, which its `proxy` token may call.
- A `nexus.player.roles` event re-reads that player's roles. Every online player is re-read every `roles-refresh-seconds` and after a broker reconnect, so a missed event heals. A newer read always wins over an overtaken one. A failed read keeps the previous roles.
- The bundle is read on every permission check, so a role change applies to the next command without a relog. The client's command list updates at the next server switch.
- `plugins/nexus-proxy/roles.json` can rename roles, change prefixes and add or remove nodes. A malformed override is logged and ignored at startup, and refused by `/nexusproxy reload`.

The control plane ranks staff actions from profile roles too: a player who holds a staff command only through a permission plugin is refused ([staff hierarchy](moderation.md#staff-hierarchy)).

## Commands

| Command | Action | Permission |
| --- | --- | --- |
| `/hub`, `/lobby` | Move to an available lobby and cancel a pending wake | Player |
| `/join <slug-or-host>` | Resolve a host and join or wait for it | Player |
| `/play <game> [mode]`, `/leavequeue` | Enter or leave matchmaking. The leader queues the party. | Player |
| `/party invite <player>`, `/party accept <party-id>`, `/party leave\|list\|warp` | Manage the party. Warp brings members to the leader. | Player |
| `/find <player>` | Show the current proxy and backend | `nexus.proxy.find` (moderator role) |
| `/send <player> <server-id>` | Request transfer to a READY backend | `nexus.proxy.send` (admin role) |
| `/alert <MiniMessage>` | Broadcast network-wide | `nexus.proxy.alert` (admin role) |
| `/nexusproxy status\|reload` | Show local counts or reload configuration | `nexus.proxy.admin` (admin role) |

Player arguments accept an online name or UUID. Remote names use the server heartbeat roster and location KV, so a newly joined remote player can appear by UUID before their name appears in the next heartbeat.

## Metrics

Scrape `GET /metrics` on the configured listener. `nexus_proxy_players` is the local connected count. `nexus_proxy_resolve_seconds_count` and `nexus_proxy_resolve_seconds_sum` measure actual ResolveHost RPCs including failures. `nexus_proxy_wake_requests_total` counts RPC responses carrying `waking=true`, including requests for a wake already in progress. `nexus_proxy_transfer_rejections_total` counts local assignment and warp destinations rejected by a failed lookup, readiness or access check. The log records the player and server ID. Counters have no hostname or player labels.
