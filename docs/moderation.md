# Network moderation

Moderation provides network-wide and server-scoped bans, mutes, kicks, and warnings. Velocity checks bans at authenticated login and backend transfer. NexusCore checks mutes on Paper chat and lets players file reports from their current server.

Staff can issue and revoke punishments, page through a player's history, inspect shared-IP associations, list and manage reports, and send staff chat. Proxies and servers use `GetActivePunishments` for enforcement. Paper calls `CreateReport` on behalf of the reporter.

## Control-plane wiring

Mount [ModerationService](../proto/nexus/v1/moderation.proto) on the existing Connect listener. The moderation handler verifies the same Ed25519 public key as the other Nexus services and applies its own role and actor checks.

In `services/cmd/controlplane/main.go`, initialize a moderation store in the existing store branches in `run`. The PostgreSQL constructor shares the existing pool and applies its embedded Goose migrations under `goose_moderation_version`.

```go
// Import github.com/InfinityZ25/nexus/services/internal/moderation.
var moderationStore moderation.Store
if cfg.store == "memory" {
    moderationStore = moderation.NewMemoryStore()
    // Initialize the existing control-plane memory store here too.
} else {
    // Open and initialize the existing pool and control-plane store first.
    moderationStore, err = moderation.NewPostgresStore(init, pool)
    if err != nil {
        return err
    }
}
```

Pass `moderationStore` into `serve`. Use the existing `*controlplane.NATSBus` as the publisher and the existing errgroup context for the worker. Give the outer mux to `httpAPI.Handler`. The fourth argument is a `moderation.ProfileReader`, which supplies player roles for the [staff hierarchy](#staff-hierarchy). The control-plane service implements it with `GetProfile`. An optional `moderation.WithReportPolicy(...)` replaces the default [report limits](#report-limits).

```go
mux := http.NewServeMux()
mux.Handle(moderation.NewHandler(moderationStore, key, log, service))
mux.Handle("/", service.Handler(key, synced.Load))
group.Go(func() error {
    return moderation.RunEvents(ctx, moderationStore, bus, log)
})
```

Use PostgreSQL in replicated deployments. The store commits each successful mutation, its audit row, and any event in one transaction. The worker retries pending events and prunes IP sightings older than 30 days. Core NATS delivers events to connected subscribers. A retry can produce a duplicate event, and the plugins deduplicate one-shot notifications. Kicks, warnings, and staff chat older than 30 seconds are skipped on receipt. Durable bans and mutes are enforced from the store.

### Credentials

- `admin` and `moderator` claims authorize staff RPCs. A regular `proxy` credential can query active punishments and record hashed sightings. `server` and `lobby` credentials can query active punishments and file reports for their signed server ID.
- A token the control plane issued to a workload (`server_uid` claim) must belong to the live MinecraftServer it names, and may then call only `GetActivePunishments` and `CreateReport`. Lobbies and player-owned persistent worlds always get one. Minigame and CustomGame servers get a moderation-only `server` token when the chart sets `auth.paperModeration` (`NEXUS_PAPER_MODERATION=true`). The agent holds the token and relays Paper's calls, so Paper needs no `NEXUS_TOKEN` of its own.
- Give Velocity its usual `NEXUS_TOKEN` for enforcement and a dedicated `NEXUS_MODERATION_STAFF_TOKEN` with role `moderator` and subject `moderator:proxy/<proxy-id>` for staff commands. Velocity checks the Minecraft permission and supplies the authenticated staff player's UUID. The API records both the signed proxy principal and the actor. Console actions use the signed principal as actor.
- Direct staff credentials use `admin:<name>` or `moderator:<name>` and act as their signed subject. Restrict private signing keys and moderator bearer tokens to trusted operators and proxies.
- Produce the delegated credential on the machine holding the private key. Inject the output through the deployment's secret management and rotate it before expiration. Restart Velocity to pick up a changed staff credential.

```sh
cd services
go run ./internal/moderation/cmd/moderation-token \
  -private-key-file /secure/controlplane-ed25519.pem -name proxy/edge-1 -ttl 24h
```

### NATS subjects

All payloads are binary protobuf. Give the control plane publish access and grant subscriptions as shown. With `auth.paperModeration`, the bundled chart lets the shared `agent` and `lobby` broker users, and every eligible [per-server login](controlplane.md#per-server-nats-credentials), subscribe to the punishment and report subjects.

| Subject | Event | Subscribers |
| --- | --- | --- |
| `nexus.moderation.punishment` | `PunishmentEvent` | Velocity and Paper |
| `nexus.moderation.report` | `ReportEvent` | Paper |
| `nexus.moderation.staff-chat` | `StaffChatEvent` | Velocity |

Punishment events carry the information clients need for enforcement and player notices. Report notices carry an ID, category, target UUID, and server ID. Staff retrieve private report evidence through Connect.

## Enforcement and settings

Enable moderation after mounting the handler and starting its outbox worker. Set `NEXUS_MODERATION_ENABLED=true` on the Velocity and managed Paper processes. Both plugins default to disabled. Configure settings consistently on the relevant replicas.

| Component | Setting | Default and behavior |
| --- | --- | --- |
| Velocity | `moderation-enabled` | `false` |
| Velocity | `moderation-fail-closed` | `false` permits login and transfer when the check fails. `true` denies them with an availability message. |
| Velocity | `moderation-cache-seconds` | `5`, accepted range 1–30. Ban events invalidate relevant lookups. Temporary bans also expire locally. |
| Velocity | `moderation-appeal-url` | Optional HTTPS appeal URL displayed on ban screens. Ban screens show the reason and the remaining time or permanent duration. |
| Velocity | `NEXUS_MODERATION_IP_KEY` | Optional Base64-encoded network secret of at least 32 bytes. Use the same key on all proxies for IP checks and account associations. |
| Velocity | `NEXUS_MODERATION_STAFF_TOKEN` | Required for staff commands. Use the delegated credential described above. |
| Paper | `moderation.enabled` | `false`. `NEXUS_MODERATION_ENABLED` overrides it. |
| Paper | `moderation.mute-fail-closed` | `false` permits chat after an unavailable RPC when there is no known active mute. `true` blocks chat when status is unavailable. Chat waits for the initial check and known mutes remain enforced during an outage until expiry or revocation. |
| Paper | `moderation.mute-refresh-seconds` | `5`, clamped to 1–30. Events update connected sessions immediately and periodic reads reconcile missed changes. |
| Paper | `moderation.report-chat-lines` | `10`, clamped to 0–20. Reports attach the last eligible chat lines visible to the reporter when the command was opened. |

Velocity file keys can also be supplied with the usual `NEXUS_` prefix, uppercase letters, and underscores. `/nexusproxy reload` rereads the ban cache TTL, fail policy, appeal URL, and translations. Restart Velocity to change enablement, IP key, or staff credential.

A scoped ban blocks entry to its server. A player already connected there is disconnected on a confirmed ban event. A scoped kick or warning targets sessions on that server. A network ban applies before routing, including on default entry addresses. A logged-in proxy session that misses a ban event is checked at its next backend transfer.

The proxy hashes connection addresses using HMAC-SHA256 over four IPv4 or sixteen IPv6 address bytes. IPv4-mapped IPv6 addresses use the four IPv4 bytes. Raw connection addresses stay at the proxy. The API validates lowercase hex digests and returns match flags or associated player UUIDs. Keep the key stable across replicas. A key rotation changes future matches and affects existing explicit IP bans. `FindAlts` returns recent shared-IP accounts as investigative leads. Applying a ban by IP requires an explicit digest on the staff RPC.

## Staff hierarchy

The API ranks every actor and target and applies the hierarchy to online and offline players alike. Player ranks come from the `roles` on the stored profile, so a target does not have to be connected.

| Rank | Who holds it |
| --- | --- |
| Operator | A direct `admin:<name>` credential |
| Admin | A player whose profile has the `admin` role |
| Moderator | A player whose profile has the `moderator` role, a direct `moderator:<name>` credential, or the proxy console |
| Player | Everyone else, including a UUID with no profile |

- `IssuePunishment` returns `permission_denied` when the target's rank equals or exceeds the actor's. This covers bans, mutes, kicks and warnings at network or server scope. A moderator cannot punish a moderator or an admin, and an admin cannot punish another admin. Only an operator credential can act against an admin.
- On a lookup with a UUID and IP digest, a ban against a different UUID applies only when its recorded issuer rank exceeds the connecting player's current rank. This also protects staff on a newly shared address or after a promotion, even for an existing ban. Velocity caches lookup results for the configured ban cache TTL. A digest-only lookup lists bans on the address. Direct UUID bans stay in force until expiry or revocation.
- Each punishment stores the rank it was issued with. `RevokePunishment` requires that rank or a higher one, whether the request names a punishment ID or a player, kind and scope. A request that selects several punishments lifts all of them or none. A later promotion or demotion of the issuer does not change the stored rank.
- A staff player acting through a trusted proxy has passed that proxy's command permission check and acts as at least a moderator. Admin authority always requires the `admin` profile role. Give every staff member the matching profile role, as described under [Roles](#roles). Without it the hierarchy treats them as a regular player when someone targets them.
- When roles cannot be read, the request fails with `unavailable` and changes nothing.
- Punishments that predate the rank column and were issued for a staff player need an admin to revoke. Those issued with a direct credential keep that credential's rank.

## Roles

A player's roles live on their profile (`PlayerProfile.roles`). [PlayerService](../proto/nexus/v1/player.proto) changes them with `SetPlayerRoles` and lists their holders with `ListStaff`. Role names are exact and lower case.

| Role | Effect |
| --- | --- |
| `admin` | Admin rank in the staff hierarchy. May manage the `moderator` and `host` roles from the dashboard's Staff page. |
| `moderator` | Moderator rank in the staff hierarchy. |
| `host` | Marks event hosts. It carries no rank. |

`SetPlayerRoles` takes the player's UUID and their complete new role set. An empty set removes every role. Two kinds of caller are accepted:

- An operator credential (`admin:<name>`) sets any roles for any player.
- A signed-in dashboard player whose profile has `admin` sets `moderator` and `host`. They cannot grant or remove `admin`, change a player who holds `admin`, or change their own roles. Those requests return `permission_denied`.

Lobby, proxy, world and agent tokens are refused. `ListStaff` accepts the same two callers. It returns every player with at least one role, highest rank first, with their last login and the time and signed principal of the last change. An optional `role` narrows the list.

- The player need not have joined. `SetPlayerRoles` creates the profile, and the first login fills in the name.
- The hierarchy reads roles on each request, so a change applies to the next staff action. Minecraft command permissions on Velocity stay with your permissions plugin.
- A connected player gets a chat notice over `nexus.player.message` that names their new roles. It carries no actor and no reason.
- Repeating a change is a no-op.

### Audit log

Each applied change adds a row to `player_role_changes` in the transaction that changes the profile. The row holds the target, the signed principal (`admin:<name>` or `player:<uuid>`), the roles before and after, the optional reason and the time.

```sql
SELECT document->>'at' AS at, group_id AS player, document->>'actor' AS actor,
       document->'before' AS before, document->'after' AS after, document->>'reason' AS reason
FROM player_role_changes ORDER BY id;
```

A refused request changes nothing and writes no row. The control plane logs it as `role change denied` with the caller's principal, the target and the requested roles. The memory store keeps roles and the log until the process restarts.

### Naming the first administrator

No role exists after installation, and only an operator credential can grant `admin`. Run these steps where the control plane's signing key is available. Reach the API through port-forwarding or your management endpoint.

```sh
export NEXUS_CONTROLPLANE_URL=http://127.0.0.1:8080
export NEXUS_TOKEN=$(nexusctl tokens mint -key /secure/nexus/jwt.pem -role admin -id ops -ttl 15m)
PLAYER_UUID=00000000-0000-0000-0000-000000000000   # the administrator's Minecraft UUID

nexusctl players roles set -reason 'first administrator' "$PLAYER_UUID" admin
nexusctl players roles get "$PLAYER_UUID"
nexusctl staff list
```

1. Mint a short-lived token. The `-id` becomes the principal in the audit log, so use a name that identifies the operator.
2. Grant `admin` to the player's Minecraft UUID. List several roles to grant more than one, for example `admin moderator`.
3. That player signs in to the dashboard and opens **Staff** to name moderators and hosts. See [the dashboard guide](web.md#staff-administration).
4. Unset `NEXUS_TOKEN` when done.

Further administrators also need an operator credential. `nexusctl players roles set` replaces the whole set, so name every role the player should keep. Remove all of a player's roles with `nexusctl players roles set -clear UUID`. `nexusctl staff list -role moderator` filters the list, and `-o json` prints the API response.

## Report limits

`CreateReport` enforces two bounds in the transaction that stores the report, so concurrent requests and several replicas cannot exceed them.

| Bound | Default | Error |
| --- | --- | --- |
| Reports per reporter, across all servers and targets | 5 in a rolling 10 minutes | `resource_exhausted` |
| Same reporter, target, server and category | 1 in 30 minutes | `already_exists` |

A rejected report is not stored and produces no staff notification. Paper shows `moderation.report.cooldown` for the rate limit and `moderation.report.duplicate` for a repeated report. Other failures keep the generic `moderation.report.failed` message. Change the bounds with `moderation.WithReportPolicy(moderation.ReportPolicy{...})` when mounting the handler. A zero `Limit` or `DuplicateWindow` disables that bound.

## Commands and permissions

Velocity staff commands accept an online name or a UUID. Use a UUID for offline players. Confirmations name the player: the online username, a name from the network's heartbeats, or the stored profile for a UUID argument. Hover over the name to see the UUID, or click to copy it. When no source knows the name, the confirmation shows the UUID. Scope is network-wide by default. Use one duration unit from `s`, `m`, `h`, `d`, or `w`, such as `30m`. Supply flags before the reason. Enter `--` to start a reason that begins with `--`. The evidence flag accepts a single reference without spaces.

| Command | Permission |
| --- | --- |
| `/ban <target> [--server=<id>] [--evidence=<ref>] <reason>` | `nexus.moderation.ban` |
| `/tempban <target> <duration> [--server=<id>] [--evidence=<ref>] <reason>` | `nexus.moderation.tempban` |
| `/unban <target> [--server=<id>] <reason>` | `nexus.moderation.unban` |
| `/mute <target> [--server=<id>] [--evidence=<ref>] <reason>` | `nexus.moderation.mute` |
| `/tempmute <target> <duration> [--server=<id>] [--evidence=<ref>] <reason>` | `nexus.moderation.tempmute` |
| `/unmute <target> [--server=<id>] <reason>` | `nexus.moderation.unmute` |
| `/kick <target> [--server=<id>] [--evidence=<ref>] <reason>` | `nexus.moderation.kick` |
| `/warn <target> [--server=<id>] [--evidence=<ref>] <reason>` | `nexus.moderation.warn` |
| `/history <target> [cursor]` | `nexus.moderation.history` |
| `/alts <target>` | `nexus.moderation.alts` |
| `/reports list [all\|open\|claimed\|resolved] [cursor]`, `/reports show <id>` | `nexus.moderation.reports.view` |
| `/reports claim <id>` | `nexus.moderation.reports.claim` |
| `/reports resolve <id> <resolution>` | `nexus.moderation.reports.resolve` |
| `/sc <message>` | `nexus.moderation.staffchat` |
| Paper `/report <local-player> <reason>` | `nexus.moderation.report` (default true) |
| Paper staff report notifications | `nexus.moderation.reports.notify` (default op) |

Staff commands are also subject to the [staff hierarchy](#staff-hierarchy), and `/report` to the [report limits](#report-limits). The report menu offers cheating, chat abuse, griefing, and other. The report claimant (or a direct admin) can resolve the report. Successful and rejected authenticated staff RPCs are audited with their signed principal, actor, action, target ID when available, timestamp, and result. The audit row omits staff chat text.

## Verification

```sh
make proto
cd services && go test -race ./internal/moderation/...
cd services && go test -race -run 'Role|ListStaff' ./internal/controlplane/ ./internal/nexusctl/
```

From the repository root, run `./gradlew :proxy:velocity:build :platform:paper-core:build`. The Go contract test runs against memory by default. Set `NEXUS_TEST_POSTGRES_URL` to a test database where the user can create schemas to run the same test against migrated PostgreSQL.
