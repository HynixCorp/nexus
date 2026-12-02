# Nexus control plane

The control plane serves the networking and moderation services in `proto/nexus/v1` over Connect and gRPC. Web authentication and billing are opt-in. Port 8080 accepts HTTP/1.1 and cleartext HTTP/2. `GET /healthz` checks process liveness. `GET /readyz` checks the Kubernetes catalog sync, PostgreSQL and JetStream. Prometheus scrapes `GET /metrics` on port 9090.

## Configuration

Flags override environment variables. Durations use Go syntax such as `30s` or `5m`.

| Environment variable | Flag | Default or purpose |
| --- | --- | --- |
| `NEXUS_CONTROLPLANE_ADDR` | `--addr` | `:8080` |
| `NEXUS_METRICS_ADDR` | `--metrics-addr` | `:9090` |
| `NEXUS_STORE` | `--store` | `postgres`. Use `memory` for disposable metadata |
| `NEXUS_DATABASE_URL` | `--database-url` | PostgreSQL DSN, required for the PostgreSQL store |
| `NEXUS_NATS_URL` | `--nats-url` | `nats://localhost:4222`, with JetStream enabled |
| `NEXUS_NAMESPACE` | `--namespace` | `POD_NAMESPACE` or `nexus` |
| `KUBECONFIG` | `--kubeconfig` | Kubernetes client discovery, including in-cluster credentials |
| `NEXUS_PLAY_DOMAIN` | `--play-domain` | `play.example.test`. Point the wildcard below it at Velocity |
| `NEXUS_JWT_PRIVATE_KEY_FILE` | `--jwt-private-key-file` | Helm-compatible PKCS#8 Ed25519 PEM, or base64 Ed25519 seed or private key |
| `NEXUS_JWT_PUBLIC_KEY_FILE` | `--jwt-public-key-file` | Optional verification-only Ed25519 PKIX PEM or base64 public key. Takes precedence on the API server |
| `NEXUS_PING_COOLDOWN` | `--ping-cooldown` | `1m` per server. Pings and authenticated guest joins have independent cooldowns |
| `NEXUS_SNAPSHOT_ISSUER` | `--snapshot-issuer` | `disabled`. Choose `minio`, `b2`, or explicitly opt in to `shared` |
| `NEXUS_S3_ENDPOINT`, `NEXUS_S3_BUCKET` | `--s3-endpoint`, `--s3-bucket` | MinIO issuer endpoint and bucket. The environment variables also name the snapshot store for new worlds and for deletion cleanup |
| `NEXUS_S3_REGION` | | Region of the snapshot store used by deletion cleanup. Defaults to `us-east-1` |
| `NEXUS_SNAPSHOT_CLEANUP_ACCESS_KEY_ID`, `NEXUS_SNAPSHOT_CLEANUP_SECRET_ACCESS_KEY` | | Key pair that lists and deletes object versions beneath `servers/`. Defaults to the MinIO administrator with the `minio` issuer, and otherwise to the ambient AWS identity |
| `NEXUS_REGION_PLANS` | | Placement catalog as `region=plan` pairs, such as `ewr=free,fra=plus`. A bare region is open to every plan. Empty disables region selection by players |
| `NEXUS_MINIO_ADMIN_ACCESS_KEY_ID`, `NEXUS_MINIO_ADMIN_SECRET_ACCESS_KEY` | | MinIO administrative issuer credentials |
| `NEXUS_B2_BUCKET_ID` | | Native B2 ID for the S3 bucket configured in the operator |
| `NEXUS_B2_ADMIN_ACCESS_KEY_ID`, `NEXUS_B2_ADMIN_SECRET_ACCESS_KEY` | | B2 application key pair with `listKeys`, `writeKeys` and `deleteKeys` |
| `NEXUS_SNAPSHOT_WRITER_ACCESS_KEY_ID`, `NEXUS_SNAPSHOT_WRITER_SECRET_ACCESS_KEY` | | Shared writer pair. Each issued Secret receives identical permissions |
| `NEXUS_DEFAULT_BOOT_TIME` | `--default-boot-time` | `30s` before a server has boot history |
| `NEXUS_TICKET_TIMEOUT` | `--ticket-timeout` | `5m` |
| `NEXUS_QUEUE_PRIORITY_MAX_WAIT` | `--queue-priority-max-wait` | `1m` before a regular ticket joins the priority group. Use `0s` for FIFO throughout. A value at or above the ticket lifetime uses half the lifetime. |
| `NEXUS_MATCHMAKING_BATCH_SIZE` | `--matchmaking-batch-size` | `64`. Base dispatch limit per pass. Helm `controlplane.matchmaking.batchSize`. |
| `NEXUS_MATCHMAKING_MAX_BATCH_SIZE` | `--matchmaking-max-batch-size` | `512`. Upper dispatch limit when demand is high. Helm `controlplane.matchmaking.maxBatchSize`. |
| `NEXUS_RESERVATION_TTL` | `--reservation-ttl` | `15s` to confirm an assignment. Seats remain reserved through the deadline and are counted once when also present in a heartbeat |
| `NEXUS_LEASE_NAME` | `--lease-name` | `nexus-controlplane`. Namespace-local Lease; only its holder runs the background workers |
| `NEXUS_WORKLOAD_TOKEN_TTL` | `--workload-token-ttl` | `24h`, at least `10m`. Lifetime of issued workload tokens, renewed at half-life |
| `NEXUS_MODERATION_OFFICIAL_SERVERS` | `--official-moderation` | `true`. Enable Paper moderation RPCs and event grants for official workloads. The legacy variable and flag still set this official-only policy. |
| `NEXUS_MODERATION_HELPER_MAX_MUTE` | | `24h`, at least `1s`. Longest temporary mute a player with only the `helper` staff role may issue |
| `NEXUS_NATS_WORKLOAD_URL` | `--nats-workload-url` | Broker URL written into per-server workload Secrets. Set it with the seed files and system-account URL to enable per-server NATS credentials |
| `NEXUS_NATS_AUTH_ACCOUNT` | `--nats-auth-account` | `$G`. Broker account that per-server logins join |
| `NEXUS_NATS_AUTH_SIGNING_SEED_FILE`, `NEXUS_NATS_AUTH_CURVE_SEED_FILE` | `--nats-signing-seed-file`, `--nats-curve-seed-file` | Account seed trusted as callout issuer and X25519 seed that decrypts the broker's requests. Create both with `controlplane nats-keys <new-directory>` |
| `NEXUS_NATS_SYSTEM_URL_FILE` or `NEXUS_NATS_SYSTEM_URL` | `--nats-system-url-file` or `--nats-system-url` | Authenticated broker URL for active grant revocation through the NATS system account. Set exactly one in per-server mode |
| `NEXUS_LOG_LEVEL` | | `info`. Logs use structured JSON |
| `NEXUS_KUBE` | `--kube` | `true`. `false` starts the [development mode without Kubernetes](#development-mode-without-kubernetes) |
| `NEXUS_STATIC_CATALOG` | `--static-catalog` | Development mode only. ServerTemplate, MinecraftServer and ServerFleet YAML file or directory |

The PostgreSQL account needs permission to apply the embedded goose migrations on startup. The Kubernetes account needs namespace-scoped read and watch access to MinecraftServers, ServerTemplates, and ServerFleets, plus create, patch, and delete on MinecraftServers and patch on ServerFleets. Credential issuance also needs get, create and patch on Secrets, and get on pods for foreground deletion. The NATS account needs access to the Nexus subjects and permission to provision the KV buckets, streams and stats consumer.

Run against an existing Nexus namespace and JetStream instance from the repository root. The example uses `NEXUS_JWT_PRIVATE_KEY_FILE` and `NEXUS_NATS_URL` from the environment.

```sh
cd services
go run ./cmd/controlplane --store=memory --namespace=nexus --play-domain=play.example.test
```

The memory store uses the same API rules and starts with empty metadata whenever the process restarts. For durable metadata, provide `NEXUS_DATABASE_URL` and omit `--store=memory`.

### Development mode without Kubernetes

`--kube=false` (or `NEXUS_KUBE=false`) runs the control plane as a single disposable process with no cluster. Local fixtures use it, such as the [moderation scenario](testing-e2e.md#moderation-through-the-proxy). It needs a JetStream broker and a signing key.

```sh
cd services
go run ./cmd/controlplane --kube=false --store=memory --static-catalog=../deploy/helm/nexus/values.yaml \
  --jwt-private-key-file=/tmp/nexus-dev.key --nats-url=nats://127.0.0.1:4222 --addr=127.0.0.1:8080 --metrics-addr=127.0.0.1:9090
```

- **Refused combinations.** The mode requires `--store=memory` and `--snapshot-issuer=disabled`. It refuses per-server NATS credentials and `--static-catalog` without `--kube=false`. The default stays `--kube=true`, so production behaviour does not change.
- **In-memory Kubernetes API.** A controller-runtime fake client replaces the cluster, and watch-fed informers deliver its objects to the same event handlers. Like an API server, it assigns UIDs and creation timestamps and advances `metadata.generation` on spec changes. Control-plane writes stay in memory, including new MinecraftServers, issued token Secrets and fleet demand. Nothing reconciles them, so servers created in this mode never boot.
- **No leader election.** The process is the only leader. Once the catalog syncs it runs the catalog reconcile, credential issuance, the moderation event outbox and cleanup at once. `/readyz` reports ready without a cluster.
- **Static catalog.** `--static-catalog` takes one YAML file or a directory of `*.yaml`, `*.yml` and `*.json` files, read in lexical order. Each document is either a rendered manifest (`apiVersion: nexus.jcedeno.us/v1alpha1`, kind `ServerTemplate`, `MinecraftServer` or `ServerFleet`) or chart values with `serverTemplates` and `serverFleets` maps, such as the chart's `values.yaml`. As in the chart, entries with `enabled: false` are skipped and a template without a persistence mode is `Ephemeral`. Objects without a namespace join `--namespace`. Another namespace, an unknown kind or field, or a duplicate name stops startup. Each object gets a UID derived from its kind, namespace and name. A MinecraftServer may carry a `status` (for example `phase: Ready` with `podIP` and `port`) so it appears in listings and routing.
- **Unbound workload tokens.** A `server` token with a `server_uid` claim normally needs a live MinecraftServer with that UID. In this mode a token naming a server that is absent from the catalog is accepted. It keeps the narrow permissions of an issued workload token (GetActivePunishments and CreateReport on moderation, its own server otherwise). A token naming a server that does exist is still checked against it. Mint one with `controlplane token --role=server --subject=server:<id> --server-uid=<any>`. To mint a token bound to a catalog server that does exist, also pass `--generation=<n>` matching the server's current token generation (development-mode issuance stamps catalog objects with generation 1 at startup).
- **Startup warning.** The process logs `DEVELOPMENT MODE (--kube=false)` at WARN. Bind it to loopback and never expose it.

## Service credentials

Send an Ed25519 JWT as `Authorization: Bearer <token>`. Issue tokens with the signing key and a service subject. The command prints the token on standard output.

```sh
cd services
TOKEN=$(go run ./cmd/controlplane token --role=proxy --subject=proxy:edge --ttl=24h)
curl -sS http://localhost:8080/nexus.v1.ServerService/ResolveHost \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -H 'Connect-Protocol-Version: 1' \
  --data '{"hostname":"example.play.example.test","isPing":true}'
```

The `proxy` and `lobby` roles may act for players. Use `proxy:<id>` and `server:<id>` subjects, respectively. Proxy tokens also authorize hostname resolution and profile login updates. In a deployment with a shared proxy token, mint subject `proxy:*`. TouchProfile takes the replica ID from `proxy_id` when the subject is shared. A credential for a single replica requires an exact match.

The MinecraftServer informer reconciles an owned `nexus-token-<id>` Secret for each Lobby, Minigame, CustomGame, player-owned Persistent world and declared official realm. Its Ed25519 token has subject `server:<id>` and the `lobby` role for lobbies or `server` for other workloads. The signed `server_uid` and revocation generation bind it to a live CR. Each API checks the workload’s scope independently. [Moderation scope](moderation.md#credentials) · [Economy scope](economy.md)

- **Expiry and renewal.** An issued token expires after `NEXUS_WORKLOAD_TOKEN_TTL` and is rewritten in its Secret once half of that has elapsed. The operator mounts the Secret as a projected file, and the agent relays Paper's control-plane calls on `http://127.0.0.1:9100`, signing each with the newest token, so running pods follow renewals and key rotations without a restart. Paper itself receives no token while the relay is active ([agent](agent.md)).
- **Revocation generation.** Each token carries a generation that must match the MinecraftServer. Replacing the Secret moves to a new generation and retires every earlier token, keeping the previous one briefly while pods pick up the new file. Hibernation retires the token the last pod used, and tokens are refused while the server is Hibernated or Terminated. Tokens issued before generations existed stay valid for one more lifetime.

An issued Persistent token may call GetServer, UpdateServer and StopServer for its own ID. It can change visibility and MOTD and request hibernation, and only for an actor who is the stored owner or an admin member **and** whom the proxy currently reports on that world. It cannot start the server or change display name, description or settings.

Membership and admin changes (`add_member_uuids`, `remove_member_uuids`, `add_admin_member_uuids`, `remove_admin_member_uuids`) need a caller that authenticated the acting player: a lobby or proxy token, the player's web session, or an admin token. The world's own token is refused with `permission_denied`, because the world could otherwise assert its owner's UUID. A world plugin sends roster edits through a lobby or the dashboard. Only the owner changes the roster. Admins are chosen among current members, and removing ordinary membership also removes the admin grant. The API returns the grants as `Server.admin_member_uuids`.

When official moderation is enabled, a current token for a network-operated lobby, Minigame fleet member, tournament arena or official realm may call `GetActivePunishments` and `CreateReport`. Player-owned Persistent workloads retain `GetActivePunishments` only. All staff RPCs require staff credentials.

`PlayerService.GetPlayerRoles` returns the network roles of up to 200 players. Proxy, lobby and every `server` token may call it, including tokens bound to a MinecraftServer, because roles are public display data. Velocity and Paper use it to apply each player's role permission bundle ([network roles](roles.md)). Role administration (`SetPlayerRoles`, `ListStaff`) accepts an admin token, which may set any roles, and a signed-in player whose roles grant the change: `owner` grants `admin` and below, `admin` grants every role below `admin`, `senior_moderator` grants `helper` ([roles and audit log](moderation.md#roles)).

Existing unbound `server:<id>` service tokens retain their original read permissions. An `agent:<id>` token can get its own server. Admin tokens use `admin:<name>` and bypass ownership and plan checks. Hold lobby and admin credentials only in workloads trusted to exercise those permissions.

## Per-server NATS credentials

By default game pods use role-wide `agent`, `lobby` or `official` broker users, so a shared credential can publish another server's heartbeat. Enable per-server credentials with chart `nats.perServer.enabled` or the workload URL, callout seeds, and system-account URL above.

- The control plane writes an owned `nexus-nats-server-<id>` Secret with the broker URL and a random password for login `nexus-server-<id>`. It adds the label `nexus.jcedeno.us/nats-workload=true` to existing Secrets on reconciliation. The namespace-scoped Secret informer lists and watches this label only. Self-managed deployments need Secret `list` and `watch` permissions in addition to the issuance permissions.
- The broker forwards each such login to the control plane over the NATS auth callout (`$SYS.REQ.USER.AUTH`). Static broker users bypass it. Every replica validates the broker's reported client IP and checks the MinecraftServer and Secret in its local informer caches. Each replica allows a burst of 20 logins per source IP and refills at 10 per second. IPv6 addresses share the limit for their /64. Hibernated, terminated and deleting servers are ineligible.
- The grant covers `nexus.server.heartbeat.<id>`, `nexus.match.result.<id>`, the `nexus_servers` key `<id>` and the login's reply inbox. Paper moderation adds its two event subjects when enabled. Grants last 24 to 30 hours, so an established connection can continue through a short control-plane outage.
- The leader checks active sessions through the system account every 10 seconds and disconnects grants when the credential changes or the server goes away. A workload token generation change rotates the NATS password. A pod reads the password at launch.
- Tests run an embedded broker and reject cross-server publishes, KV writes and reply subscriptions (`TestPerServerNATSCredentials`, `TestChartPerServerNATS`).

New connections still need a reachable callout replica, including after a broker restart. The Helm chart runs at least two control-plane replicas in per-server mode. [Broker configuration and upgrade steps](deployment.md#per-server-broker-credentials)

## Servers and routes

- Creation validates the selected ServerTemplate and its typed settings. A user-facing option can define a default, and the template's `defaultSettings` take precedence. Updates with an empty value remove a setting override. When `defaultSettings` defines that key, the operator's merge restores its configured default.
- Servers get `srv-<26 characters>` IDs (128 random bits) and unique DNS slugs. An ID is never issued twice, so `servers/<id>/` names one world's storage for good. Servers created earlier keep their 8-character IDs. An explicit slug must be available and unreserved. Generated slugs use the display name with a suffix when needed. Each server projects a dedicated `<slug>.<play-domain>` route.
- A player can request a region only from the placement catalog (`NEXUS_REGION_PLANS`) and only when their plan meets the region's minimum plan. An unknown region is `invalid_argument` and a region above the plan is `permission_denied`. The template's own region needs no catalog entry. Admin tokens can place a server anywhere.
- Owners can update membership, stop or delete servers, and request custom domains. Owners and members can start their server. An authenticated guest can start a sleeping public or unlisted server unless its `wakeOnJoin` setting is `false`. A guest's StartServer reply carries the public directory fields and the phase only, without members, admins, settings, owner or address. Guest starts share the same per-server cooldown with guest logins. A viewer UUID limits listings to public, owned, or member servers. Private hostname access requires ownership or membership.
- ListServers filters, orders and limits in the store. PostgreSQL returns one page per query with a keyset cursor. The memory store applies the same rules.
- Create and management RPCs durably record desired changes. The control plane submits the MinecraftServer change and retries transient Kubernetes failures. The operator controls status and pod lifecycle. Start requests `Running`. Stop requests `Hibernated` for persistent worlds and `Terminated` for ephemeral games. Delete hides the server from routing and listings immediately, then retires it through the operator before removing its CR and metadata.
- The control plane treats a server's runtime as gone only when the operator's `RetirementConfirmed` status condition is True for the current `metadata.generation`. A deleted or terminated server counts against its owner's server limit until then, and a deleted server's CR is removed only then. A pod that cannot be retired (never scheduled, snapshot store unavailable, lost before its save was verified) therefore keeps its slot, and nothing is discarded. A hibernated world already has the confirmation, so deleting it removes the CR at once.
- Login through an authorized hostname wakes a hibernated server when its join policy permits. Owner and member logins can wake it even when guest wakes are disabled. A ping can wake it when `lifecycle.wakeOnPing` is enabled and its per-server cooldown has elapsed. IP addresses never trigger hostname wakes. The proxy gets an immediate reply with a boot estimate derived from prior successful boots where available.
- A custom hostname becomes routable after DNS returns both the exact verification token in TXT at `_nexus-verify.<hostname>` and a CNAME from the requested hostname to its dedicated route. Unverified and verified claims count towards the owner's total custom-domain quota.

### Custom-domain leases

- An unverified claim holds the hostname for 72 hours. Calling AddCustomDomain again returns the same token and renews the lease. An expired claim is removed and stops counting against the plan.
- The worker checks a new claim on its next pass (every 30 seconds). Each failed or timed-out check doubles the wait before the next one, from 1 minute up to 1 hour, and never past the lease end. Renewing the lease (the dashboard's **Renew lease** button) resets the wait, so renew after changing DNS for a prompt check. A plan-blocked claim is not looked up and backs off the same way. An upgrade that unblocks it resets the wait, so the next pass checks it.
- When another server already holds the hostname, AddCustomDomain records a challenge with its own token and CNAME target instead of failing. The verification worker gives the hostname to whichever claim DNS proves. A hostname's CNAME names one target, so a proven challenge replaces the earlier holder. A challenge counts against the challenger's quota and expires like any unverified claim. At most four challenges can be pending against one hostname; a fifth server gets `resource_exhausted` until one of them lapses or is proven. Renewing an existing challenge is always allowed.
- `AddCustomDomainResponse` reports `challenge` and, for an unverified claim, `lease_expires_at`. A reply without a lease is a verified hostname.
- `Server.pending_domains` lists every reserved hostname that does not route: unverified claims and challenges with their records and lease, and verified domains paused by the plan (`verified`, `plan_blocked`). Trusted services and the server's owner and delegated admins on the dashboard receive it. Public projections and lifecycle events omit it.
- A verified route is rechecked every 6 hours: its CNAME must still name the server's dedicated route. A failed lookup proves nothing and is retried after an hour. After three consecutive definitive mismatches, an hour apart, the route stops resolving and becomes an unverified claim with a fresh lease.
- Each pass handles at most 32 due verified routes and 64 due unproven claims, each group oldest `check_after` first, with 16 concurrent checks of up to 5 seconds. Verified routes have their own share and are dispatched first, so a backlog of failing claims cannot delay revalidation. A failed write affects only its own hostname; the rest of the pass continues and the hostname is retried on the next pass.

### Seed plans

| Plan | Owned servers | RAM per server | Persistent worlds | Custom domains |
| --- | ---: | ---: | --- | ---: |
| free | 1 | 2 GiB | Yes | 0 |
| plus | 3 | 4 GiB | Yes | 3 |
| pro | 10 | 8 GiB | Yes | 10 |

Plans are seeded by the migration and read from PostgreSQL. Server slots cover the player's own creations. A terminated or deleted server that used a slot releases it once the operator confirms that its runtime is gone. Only player-creatable templates and plans that meet the template's minimum rank are available for player creation.

### Plan changes

The billing webhook writes the plan and reconciles what it covers in one transaction. Every start and wake path reconciles again before it wakes a server: owner or member StartServer, guest StartServer, login through a hostname and ping through a hostname.

- Each active Lantern entitlement adds one CustomGame slot to the owner's hosting plan. Beacon adds two. The highest active tier supplies the bonus. CustomGame servers use their bonus slots first and then share the plan's general slots. Persistent worlds use general slots. Bonus slots carry the same template, memory and region limits as the hosting plan.
- The control-plane leader reconciles owners of CustomGame servers once a minute, including entitlement expiry and revocation. Creation and wake also read current entitlement counts. An excess CustomGame follows the existing ephemeral stop path, which terminates its runtime and keeps its server record and pause marker. The terminated game releases its quota slot. Its hosting slot can then be used for a new session.
- A server still being retired keeps its slot if it was subject to the player's plan. The remaining slots go to the player's oldest servers. Administrator gifts are exempt at creation, during plan reconciliation, and during retirement. A server is over quota when it is beyond the slot count, above the plan's memory limit, from a template that needs a higher plan, or in a region that needs a higher plan.
- An over-quota server is kept. A persistent world is asked to hibernate with its snapshot and an ephemeral game is asked to terminate. It carries the tag `over-quota` in `Server.tags` and a lifecycle `updated` event. StartServer returns `failed_precondition`. A login that would have woken it is denied with a message that the world is paused, and a ping does not wake it. Admin tokens can still start it.
- Custom domains beyond the plan's limit stay reserved but stop routing. Verified routes are kept before unverified claims, then the oldest claims.
- Nothing is deleted. An upgrade, or deleting another server, clears the mark at the next reconciliation. Hostname routing follows within the 15-second route cache.

## Queues and events

Queues are identified by game, mode, and preferred region. In each casual or ranked queue, a ticket has priority when any member of its validated roster holds active queue priority (Beacon). After the configured maximum wait, a regular ticket enters the same priority group. Both groups are first-in, first-out internally, using the original enqueue order even after assignment retries. The bound limits time spent behind newer priority tickets. Capacity, party sizes, region selection and ranked rating windows still determine which tickets can be assigned. The control plane caches economy reads for five seconds at most, checks the known expiry on each decision and uses FIFO if an economy refresh fails. Each game and mode maps to a `<game>-<mode>` minigame ServerFleet. When the mode is omitted, the service prefers `solo`, then `default`, then the first configured mode alphabetically. A party leader queues the full current roster. A ready server in the preferred region is selected when available, with other regions available as fallback. Within that set the service packs players into the fullest waiting or starting server with room for the full party. The initial assignment sends the whole roster in one `PlayerAssignmentEvent`. The ticket stays active at position zero until every member's unexpired `nexus_players` KV record reports the target `server_id`. Publication retries after one second, then two seconds, then every four seconds for members still missing from that backend. A timeout returns the original ticket to the queue if its overall lifetime remains. A party can be split across backends temporarily while the proxy retries or the queue reassigns it.

The store indexes each player to their active ticket and each waiting ticket to its regional queue. Enqueue and dequeue update the affected ticket and roster entries in one transaction. Assignment and reservation writes share the same transaction boundary across replicas.

When no server can fit a ticket, the control plane sets the fleet's `nexus.jcedeno.us/demand` annotation to the additional server count implied by the unmatched parties. The annotation is a nonnegative base-10 integer. The operator adds it to the fleet buffer subject to `maxReplicas`. The control plane removes the annotation when demand reaches zero.

The control plane creates `nexus_servers` and `nexus_players` JetStream KV buckets with 30-second and 60-second TTLs when absent. It reads server heartbeats from KV and confirms readiness against the MinecraftServer status projection. The durable stats consumer ingests `nexus.match.result` and the server-scoped `nexus.match.result.<id>` subjects, deduplicates by `(server_id, result_id)` when the result has a stable ID and by deterministic protobuf content for legacy results, and applies stat deltas in the same transaction as the result record.

Lifecycle, party and role events use the subjects and protobuf messages in `events.proto`. A successful `SetPlayerRoles` queues a `PlayerRolesEvent` on `nexus.player.roles` in the same transaction as the profile change, the audit row and the player's chat notice. The bundled chart lets the proxy, agent and lobby broker users and every per-server login subscribe to it. The transaction outbox retries publication across restarts. Subscribers should tolerate duplicates. A separate JetStream subject, `nexus.server.snapshot.delete`, announces the explicit deletion of a managed persistent world. The message is JSON with `server_id` and `snapshot_prefix`, where the prefix is `servers/<id>/`. It is a notification. The control plane performs the cleanup itself.

### World deletion cleanup

Removing an explicitly deleted world writes a row to `snapshot_cleanups` in the same transaction that removes the server. The row records the prefix and the object store the world was created in (endpoint, region and bucket), so cleanup keeps addressing that store after the deployment moves to another bucket. A worker on the leader purges every object version beneath the prefix and confirms that none remains. A failure is recorded with its error and retried with a backoff from one minute up to one hour, for as long as it takes. A completed row is kept for 30 days. Inspect progress with:

```sql
SELECT id, group_id AS state, document->>'attempts' AS attempts, document->>'last_error' AS last_error
FROM snapshot_cleanups ORDER BY document->>'requested_at';
```

Hosted worlds are discarded through an owner's or administrator's DeleteServer request. A hosted MinecraftServer that disappears from Kubernetes on its own loses its catalog entry and keeps its archives. If a replacement uses the old world's prefix, the control plane omits the cleanup request. Before every purge the worker checks both the database and the Kubernetes API for any MinecraftServer with that name. Legacy rows with an unknown storage target stay pending and report the reason in `last_error`. Record the verified original endpoint, bucket and region on those rows before retrying.

## Official realms

The leader reconciles `NEXUS_OFFICIAL_SERVERS` through the server catalog, with a stable ID, public visibility and an explicit delete declaration. Opted-in workloads report minute windows through the agent. Verified session events feed progression and economy, and the admission transaction also updates PlayerService stats. [Configuration and session contract](realms.md)

## Deployment limits

- Every replica maintains a catalog cache and serves the API and the optional NATS callout. The holder of the `NEXUS_LEASE_NAME` Lease runs projection, reconciliation, credential issuance, domain verification and cleanup. A replica that loses the Lease stops its workers and campaigns again while continuing to serve. PostgreSQL persists tickets, seat reservations, server operations, profiles, parties, stats and the outbox across restarts. Use the memory store on a single disposable replica.
- Deleted worlds are purged by the control plane's cleanup worker. Give its identity permission to list and delete object versions beneath `servers/` in every bucket that still holds worlds. On B2, the Terraform module's lifecycle rule also removes hidden versions after `hidden_version_days`.
- Snapshot writers are issued in owned `nexus-snapshot-<id>` Secrets with `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY`. MinIO and B2 writers are scoped to `servers/<id>/`. Backed snapshot resources carry a finalizer that keeps track of provider revocation. Keep the issuer's service, bucket and admin credentials available through deletion. Hibernation retains the credential for the next wake. See [deployment](deployment.md) for reader credentials and storage configuration.

## Optional services

Moderation starts with the control plane and applies its separate Goose migrations when using PostgreSQL. Its outbox retries publication to NATS. Enable enforcement on each client that has an appropriate credential. [Moderation configuration](moderation.md)

Set `NEXUS_WEB_ORIGIN` and `NEXUS_WEB_JWT_PRIVATE_KEY_FILE` to mount the browser auth and billing handlers. Use a dedicated PKCS#8 Ed25519 browser key. The service initializes the PostgreSQL challenge schema and prunes expired challenges. With `NEXUS_STRIPE_ENABLED=true`, it also creates the Stripe customer table and mounts `/webhooks/stripe`. Stripe requires PostgreSQL. Configure the static site and same-origin API paths as described in the dashboard guide. [Dashboard deployment](web.md)

## Verification

```sh
cd services
go build ./cmd/controlplane ./internal/controlplane/... ./internal/platform/...
go vet ./cmd/controlplane ./internal/controlplane/... ./internal/platform/...
go test ./cmd/controlplane ./internal/controlplane/... ./internal/platform/...
```

Tests use a memory store, a fake Kubernetes client, and embedded JetStream. They exercise authenticated Connect JSON and gRPC, server quotas and authorization, reconciliation after a transient failure, hostname wake policy and DNS verification, matchmaking and fleet demand, party membership, and result aggregation. Set `NEXUS_TEST_POSTGRES_URL` to also run the store contracts against PostgreSQL, including concurrent assignment and enqueue. Each run uses its own schema.
