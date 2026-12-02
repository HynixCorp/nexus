# Network moderation

Moderation provides network-wide and server-scoped bans, mutes, kicks, and warnings. Velocity checks bans at authenticated login and backend transfer. On official workloads, NexusCore checks mutes on Paper chat and lets players file reports from their current server.

Staff can issue and revoke punishments, page through a player's history, inspect shared-IP associations, list and manage reports, and send staff chat. Proxies and servers use `GetActivePunishments` for enforcement. Paper calls `CreateReport` on behalf of the reporter.

## Control-plane wiring

Mount [ModerationService](../proto/nexus/v1/moderation.proto) on the existing Connect listener. The moderation handler verifies the same Ed25519 public key as the other Nexus services and applies its own role and actor checks.

In `services/cmd/controlplane/main.go`, initialize a moderation store in the existing store branches in `run`. The PostgreSQL constructor shares the existing pool and applies its embedded Goose migrations under `goose_moderation_version`.

```go
// Import github.com/HynixCorp/nexus/services/internal/moderation.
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

Pass `moderationStore` into `serve`. Use the existing `*controlplane.NATSBus` as the publisher and the existing errgroup context for the worker. Give the outer mux to `httpAPI.Handler`. The fourth argument is a `moderation.ProfileReader`, which supplies player roles for the [staff hierarchy](#staff-hierarchy). The control-plane service implements it with `GetProfile`. An optional `moderation.WithReportPolicy(...)` replaces the default [report limits](#report-limits), and `moderation.WithHelperMuteLimit(...)` the helper mute bound (the control plane reads `NEXUS_MODERATION_HELPER_MAX_MUTE`, default `24h`).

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

- `admin` and `moderator` claims authorize staff RPCs. A regular `proxy` credential can query active punishments and record hashed sightings. Network staff commands entered in-game are handled by Velocity and require a network staff role.
- The moderation service checks each Paper workload token against its live MinecraftServer, token generation, kind, and ownership. With `auth.moderation.officialServers` enabled (the default), network-operated lobbies, official Minigame fleets, tournament arenas and declared realms can call `GetActivePunishments` and `CreateReport` for their server. Player-owned Persistent workloads retain punishment lookups. Player-hosted workloads have no report or staff RPC scope. The pod agent relays Paper’s requests with the renewable token.
- Give Velocity its usual `NEXUS_TOKEN` for enforcement and a dedicated `NEXUS_MODERATION_STAFF_TOKEN` with role `moderator` and subject `moderator:proxy/<proxy-id>` for staff commands. Velocity checks the Minecraft permission and supplies the authenticated staff player's UUID. The API then ranks that player from their profile roles only: a player without a staff role is refused, even if a permission plugin granted the command. The API records both the signed proxy principal and the actor. Console actions use the signed principal as actor.
- Direct staff credentials use `admin:<name>` or `moderator:<name>` and act as their signed subject. Restrict private signing keys and moderator bearer tokens to trusted operators and proxies.
- Produce the delegated credential on the machine holding the private key. Inject the output through the deployment's secret management and rotate it before expiration. Restart Velocity to pick up a changed staff credential.

```sh
cd services
go run ./internal/moderation/cmd/moderation-token \
  -private-key-file /secure/controlplane-ed25519.pem -name proxy/edge-1 -ttl 24h
```

### NATS subjects

All payloads are binary protobuf. With `auth.moderation.officialServers`, the `lobby` and `official` broker roles can subscribe to punishment and report subjects. Per-server NATS mode grants the same subscriptions to eligible official workloads. Player-hosted workloads use broker grants that exclude both subjects.

| Subject | Event | Subscribers |
| --- | --- | --- |
| `nexus.moderation.punishment` | `PunishmentEvent` | Velocity and Paper |
| `nexus.moderation.report` | `ReportEvent` | Paper |
| `nexus.moderation.staff-chat` | `StaffChatEvent` | Velocity |

Punishment events carry the information clients need for enforcement and player notices. Report notices carry an ID, category, target UUID, and server ID. Staff retrieve private report evidence through Connect.

## Enforcement and settings

The Helm chart enables Paper moderation on official workloads. Set `NEXUS_MODERATION_ENABLED=true` on Velocity to enable proxy enforcement and configure its dedicated staff credential to enable staff commands. For unmanaged development Paper servers, `NEXUS_MODERATION_ENABLED` overrides the plugin setting.

Player-owned Persistent and CustomGame servers do not enforce network mutes in chat. Network bans still apply at the proxy. Velocity disconnects modern Java clients when a plugin cancels signed chat, so the proxy cannot enforce chat mutes through that event. [Velocity chat cancellation behavior](https://github.com/PaperMC/Velocity/issues/1226)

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

The API ranks every actor and target and applies the hierarchy to online and offline players alike. Player ranks come from the `roles` on the stored profile, so a target does not have to be connected. The role catalog, who may grant which role and how roles reach Velocity and Paper are in [Network roles](roles.md).

| Rank | Who holds it |
| --- | --- |
| Operator (60) | A direct `admin:<name>` credential |
| Owner (50) | A player whose profile has the `owner` role |
| Admin (40) | A player with the `admin` role |
| Senior moderator (30) | A player with the `senior_moderator` role |
| Moderator (20) | A player with the `moderator` role, a direct `moderator:<name>` credential, or the staff proxy's console |
| Helper (10) | A player with the `helper` role |
| Player (0) | Everyone else, including a UUID with no profile and players holding only `media`, `host` or `builder` |

- **Strict roles.** A staff player acting through the trusted proxy holds only the rank of their profile roles. A player without a staff role is refused every staff RPC with `permission_denied` (`a staff role is required for moderation actions`), whatever the proxy's permission check allowed. The refusal is audited with the player as actor.
- **Least rank per action** for a staff player acting through the proxy. Direct credentials and the proxy console keep full access at their own rank.

  | Action | Least rank |
  | --- | --- |
  | Warn, kick, temporary mute up to `NEXUS_MODERATION_HELPER_MAX_MUTE` (default 24h), list and claim reports, staff chat | Helper |
  | Ban, temporary ban, permanent or longer mute, revoke, history, alt lookup, resolve a report | Moderator |
  | Ban by IP digest (`ip_hash`) | Senior moderator |
  | Any staff RPC not listed | Moderator |

- `IssuePunishment` returns `permission_denied` when the target's rank equals or exceeds the actor's. This covers bans, mutes, kicks and warnings at network or server scope. A moderator cannot punish a moderator or an admin, and an admin cannot punish another admin. Only an operator credential can act against an owner.
- On a lookup with a UUID and IP digest, a ban against a different UUID applies only when its recorded issuer rank exceeds the connecting player's current rank. This also protects staff on a newly shared address or after a promotion, even for an existing ban. Velocity caches lookup results for the configured ban cache TTL. A digest-only lookup lists bans on the address. Direct UUID bans stay in force until expiry or revocation.
- Each punishment stores the rank it was issued with. `RevokePunishment` requires that rank or a higher one, whether the request names a punishment ID or a player, kind and scope, so a senior moderator lifts what moderators and helpers issued. A request that selects several punishments lifts all of them or none. A later promotion or demotion of the issuer does not change the stored rank.
- A report's claimant resolves it. An admin-ranked player or an operator credential may also resolve a report someone else claimed, or one nobody claimed.
- When roles cannot be read, the request fails with `unavailable` and changes nothing.
- Ranks are stored in `moderation_punishments.issuer_rank` with spaced values so a new level fits between two others. Migration `00005_staff_ranks.sql` remapped rows written with the earlier 1/2/3 values to 20/40/60. Punishments that predate the rank column and were issued for a staff player need an admin to revoke. Those issued with a direct credential keep that credential's rank.

## Roles

A player's roles live on their profile (`PlayerProfile.roles`). [PlayerService](../proto/nexus/v1/player.proto) changes them with `SetPlayerRoles`, lists their holders with `ListStaff` and serves them to proxies and servers with `GetPlayerRoles`. Role names are exact and lower case: `owner`, `admin`, `senior_moderator`, `moderator`, `helper`, `media`, `host` and `builder`. [Network roles](roles.md) describes each one.

`SetPlayerRoles` takes the player's UUID and their complete new role set. An empty set removes every role. Two kinds of caller are accepted:

- An operator credential (`admin:<name>`) sets any roles for any player, including `owner`.
- A signed-in dashboard player may add or remove only the roles their own roles grant: `owner` grants `admin` and every role below it, `admin` grants every role below `admin`, `senior_moderator` grants `helper`. They cannot change their own roles or those of a player whose staff rank equals or exceeds theirs. Those requests return `permission_denied`.

Lobby, proxy, world and agent tokens are refused. `ListStaff` accepts operator credentials and every player whose roles grant a role. It returns every player with at least one role, highest display priority first, with their last login and the time and signed principal of the last change. An optional `role` narrows the list.

- The player need not have joined. `SetPlayerRoles` creates the profile, and the first login fills in the name.
- The hierarchy reads roles on each request, so a change applies to the next staff action. Velocity and Paper apply the matching permission bundles and refresh them when the roles change.
- An applied change publishes a `PlayerRolesEvent` on `nexus.player.roles` and sends the connected player a chat notice over `nexus.player.message` that names their new roles. Neither carries the actor or the reason.
- Repeating a change is a no-op.

### Audit log

Each applied change adds a row to `player_role_changes` in the transaction that changes the profile. The row holds the target, the signed principal (`admin:<name>` or `player:<uuid>`), the roles before and after, the optional reason and the time.

```sql
SELECT document->>'at' AS at, group_id AS player, document->>'actor' AS actor,
       document->'before' AS before, document->'after' AS after, document->>'reason' AS reason
FROM player_role_changes ORDER BY id;
```

A refused request changes nothing and writes no row. The control plane logs it as `role change denied` with the caller's principal, the target and the requested roles. The memory store keeps roles and the log until the process restarts.

### Naming the first owner

No role exists after installation. An operator credential names the first owner with `nexusctl players roles set UUID owner`, as described in [Network roles](roles.md#name-the-first-owner). The owner then names admins on the dashboard's **Staff** page ([dashboard guide](web.md#staff-administration)), admins name the rest of the staff, and senior moderators name helpers. `nexusctl players roles set` replaces the whole set, so name every role the player should keep. Remove all of a player's roles with `nexusctl players roles set -clear UUID`. `nexusctl staff list -role moderator` filters the list, and `-o json` prints the API response.

## Dashboard staff panel

The [staff panel](web.md#staff-panel) uses the same-origin browser session to determine the actor. It rejects a caller-supplied actor UUID. The moderation service looks up the current player roles and applies the same rank checks used for in-game staff. For a report claimed in either interface, the claim belongs to the same player UUID in both.

- Helpers can issue warnings, kicks and temporary mutes up to the configured limit. A moderator can issue bans and permanent mutes. An explicit IP-linked ban through a browser player session requires senior moderator or higher. Enter a digest prepared through existing operator tooling.
- Moderators can revoke active punishments subject to the recorded authority. They can extend active temporary punishments with a reason and a later expiry if they also outrank the target. An extension keeps the punishment ID and original reason and evidence. Subsequent changes must respect the highest rank that issued or extended it.
- Helpers can add notes to reports they claimed. Moderators can also resolve those claims. Admins may add notes to and resolve any unresolved report. Reports can hold up to 50 notes. Notes, attached chat and guard reports are private to staff.
- Admins and owners can decide pending ranked holds for matches they did not play. Confirming requires a higher staff rank than every participant. The disposition is recorded with the signed-in player, reason and timestamp. NexusGuard reports provide supporting evidence for the same player and server. [NexusGuard workflow](guard.md#staff-workflow)
- The audit log shows moderation reads, writes and denials, applied role changes, and tournament and seasonal-event actions. Hosting-console logs are available to admins and owners and include command verbs and delivery results. Console arguments stay outside the log.

## Report limits

`CreateReport` enforces two bounds in the transaction that stores the report, so concurrent requests and several replicas cannot exceed them.

| Bound | Default | Error |
| --- | --- | --- |
| Reports per reporter, across all servers and targets | 5 in a rolling 10 minutes | `resource_exhausted` |
| Same reporter, target, server and category | 1 in 30 minutes | `already_exists` |

A rejected report is not stored and produces no staff notification. Paper shows `moderation.report.cooldown` for the rate limit and `moderation.report.duplicate` for a repeated report. Other failures keep the generic `moderation.report.failed` message. Change the bounds with `moderation.WithReportPolicy(moderation.ReportPolicy{...})` when mounting the handler. A zero `Limit` or `DuplicateWindow` disables that bound.

## Commands and permissions

Velocity staff commands accept an online name or a UUID. Use a UUID for offline players. Confirmations name the player: the online username, a name from the network's heartbeats, or the stored profile for a UUID argument. Hover over the name to see the UUID, or click to copy it. When no source knows the name, the confirmation shows the UUID. Scope is network-wide by default. Use one duration unit from `s`, `m`, `h`, `d`, or `w`, such as `30m`. Supply flags before the reason. Enter `--` to start a reason that begins with `--`. The evidence flag accepts a single reference without spaces.

| Command | Permission | Least role |
| --- | --- | --- |
| `/ban <target> [--server=<id>] [--evidence=<ref>] <reason>` | `nexus.moderation.ban` | moderator |
| `/tempban <target> <duration> [--server=<id>] [--evidence=<ref>] <reason>` | `nexus.moderation.tempban` | moderator |
| `/unban <target> [--server=<id>] <reason>` | `nexus.moderation.unban` | moderator |
| `/mute <target> [--server=<id>] [--evidence=<ref>] <reason>` | `nexus.moderation.mute` | moderator |
| `/tempmute <target> <duration> [--server=<id>] [--evidence=<ref>] <reason>` | `nexus.moderation.tempmute` | helper (up to 24h), moderator |
| `/unmute <target> [--server=<id>] <reason>` | `nexus.moderation.unmute` | moderator |
| `/kick <target> [--server=<id>] [--evidence=<ref>] <reason>` | `nexus.moderation.kick` | helper |
| `/warn <target> [--server=<id>] [--evidence=<ref>] <reason>` | `nexus.moderation.warn` | helper |
| `/history <target> [cursor]` | `nexus.moderation.history` | moderator |
| `/alts <target>` | `nexus.moderation.alts` | moderator |
| `/reports list [all\|open\|claimed\|resolved] [cursor]`, `/reports show <id>` | `nexus.moderation.reports.view` | helper |
| `/reports claim <id>` | `nexus.moderation.reports.claim` | helper |
| `/reports resolve <id> <resolution>` | `nexus.moderation.reports.resolve` | moderator |
| `/sc <message>` | `nexus.moderation.staffchat` | helper |
| Paper `/report <local-player> <reason>` | `nexus.moderation.report` (default true) | everyone |
| Paper staff report notifications | `nexus.moderation.reports.notify` (default op) | helper |

Each role's catalog bundle grants these permissions on Velocity and Paper ([Network roles](roles.md)). A permission plugin can grant them too, but the control plane still requires the least role in the last column. Staff commands are also subject to the [staff hierarchy](#staff-hierarchy), and `/report` to the [report limits](#report-limits). The report menu offers cheating, chat abuse, griefing, and other. The report claimant, an admin-ranked player or a direct admin can resolve the report. Successful and rejected authenticated staff RPCs are audited with their signed principal, actor, action, target ID when available, timestamp, and result. The audit row omits staff chat text.

## Verification

```sh
make proto
cd services && go test -race ./internal/moderation/...
cd services && go test -race -run 'Role|ListStaff|Staff|GetPlayerRoles' ./internal/controlplane/ ./internal/nexusctl/
cd services && go test ./internal/platform/roles/
```

From the repository root, run `./gradlew :proxy:velocity:build :platform:paper-core:build`. The Go contract test runs against memory by default. Set `NEXUS_TEST_POSTGRES_URL` to a test database where the user can create schemas to run the same test against migrated PostgreSQL.

### Automated fair-play evidence

With `auth.moderation.officialServers` enabled, a Minigame fleet server, tournament arena or official realm can submit a cheating report with `CreateReportRequest.guard_evidence`, an empty reporter UUID and empty chat context. The control plane verifies the workload credential and the target's current proxy location. The service assigns the server's deterministic NexusGuard reporter UUID and includes the server kind after the reserved `[NexusGuard]` prefix. Each server can file up to five evidence reports per rolling ten minutes and one per target per thirty minutes. Staff can inspect or claim these reports through the existing workflow. [Guard operations](guard.md)
