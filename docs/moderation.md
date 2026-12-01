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
- Give Velocity its usual `NEXUS_TOKEN` for enforcement and a dedicated `NEXUS_MODERATION_STAFF_TOKEN` with role `moderator` and subject `moderator:proxy/<proxy-id>` for staff commands. Velocity checks the Minecraft permission and supplies the authenticated staff player's UUID. The API records both the signed proxy principal and the actor. Console actions use the signed principal as actor.
- Direct staff credentials use `admin:<name>` or `moderator:<name>` and act as their signed subject. Restrict private signing keys and moderator bearer tokens to trusted operators and proxies.
- Produce the delegated credential on the machine holding the private key. Inject the output through the deployment's secret management and rotate it before expiration. Restart Velocity to pick up a changed staff credential.

```sh
cd services
go run ./internal/moderation/cmd/moderation-token \
  -private-key-file /secure/controlplane-ed25519.pem -name proxy/edge-1 -ttl 24h
```

### NATS subjects

All payloads are binary protobuf. Give the control plane publish access and grant subscriptions as shown.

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
- Each punishment stores the rank it was issued with. `RevokePunishment` requires that rank or a higher one, whether the request names a punishment ID or a player, kind and scope. A request that selects several punishments lifts all of them or none. A later promotion or demotion of the issuer does not change the stored rank.
- A staff player acting through a trusted proxy has passed that proxy's command permission check and acts as at least a moderator. Admin authority always requires the `admin` profile role. Give every staff member the matching profile role. Without it the hierarchy treats them as a regular player when someone targets them.
- When roles cannot be read, the request fails with `unavailable` and changes nothing.
- Punishments that predate the rank column and were issued for a staff player need an admin to revoke. Those issued with a direct credential keep that credential's rank.

## Report limits

`CreateReport` enforces two bounds in the transaction that stores the report, so concurrent requests and several replicas cannot exceed them.

| Bound | Default | Error |
| --- | --- | --- |
| Reports per reporter, across all servers and targets | 5 in a rolling 10 minutes | `resource_exhausted` |
| Same reporter, target, server and category | 1 in 30 minutes | `already_exists` |

A rejected report is not stored and produces no staff notification. Paper shows `moderation.report.cooldown` for the rate limit and `moderation.report.duplicate` for a repeated report. Other failures keep the generic `moderation.report.failed` message. Change the bounds with `moderation.WithReportPolicy(moderation.ReportPolicy{...})` when mounting the handler. A zero `Limit` or `DuplicateWindow` disables that bound.

## Commands and permissions

Velocity staff commands accept an online name or a UUID. Use a UUID for offline players. Scope is network-wide by default. Use one duration unit from `s`, `m`, `h`, `d`, or `w`, such as `30m`. Supply flags before the reason. Enter `--` to start a reason that begins with `--`. The evidence flag accepts a single reference without spaces.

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
```

From the repository root, run `./gradlew :proxy:velocity:build :platform:paper-core:build`. The Go contract test runs against memory by default. Set `NEXUS_TEST_POSTGRES_URL` to a test database where the user can create schemas to run the same test against migrated PostgreSQL.
