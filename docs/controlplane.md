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
| `NEXUS_S3_ENDPOINT`, `NEXUS_S3_BUCKET` | `--s3-endpoint`, `--s3-bucket` | MinIO issuer endpoint and bucket |
| `NEXUS_MINIO_ADMIN_ACCESS_KEY_ID`, `NEXUS_MINIO_ADMIN_SECRET_ACCESS_KEY` | | MinIO administrative issuer credentials |
| `NEXUS_B2_BUCKET_ID` | | Native B2 ID for the S3 bucket configured in the operator |
| `NEXUS_B2_ADMIN_ACCESS_KEY_ID`, `NEXUS_B2_ADMIN_SECRET_ACCESS_KEY` | | B2 application key pair with `listKeys`, `writeKeys` and `deleteKeys` |
| `NEXUS_SNAPSHOT_WRITER_ACCESS_KEY_ID`, `NEXUS_SNAPSHOT_WRITER_SECRET_ACCESS_KEY` | | Shared writer pair. Each issued Secret receives identical permissions |
| `NEXUS_DEFAULT_BOOT_TIME` | `--default-boot-time` | `30s` before a server has boot history |
| `NEXUS_TICKET_TIMEOUT` | `--ticket-timeout` | `5m` |
| `NEXUS_RESERVATION_TTL` | `--reservation-ttl` | `15s` to confirm an assignment. Seats remain reserved through the deadline and are counted once when also present in a heartbeat |
| `NEXUS_LOG_LEVEL` | | `info`. Logs use structured JSON |

The PostgreSQL account needs permission to apply the embedded goose migrations on startup. The Kubernetes account needs namespace-scoped read and watch access to MinecraftServers, ServerTemplates, and ServerFleets, plus create, patch, and delete on MinecraftServers and patch on ServerFleets. Credential issuance also needs get, create and patch on Secrets, and get on pods for foreground deletion. The NATS account needs access to the Nexus subjects and permission to provision the KV buckets, streams and stats consumer.

Run against an existing Nexus namespace and JetStream instance from the repository root. The example uses `NEXUS_JWT_PRIVATE_KEY_FILE` and `NEXUS_NATS_URL` from the environment.

```sh
cd services
go run ./cmd/controlplane --store=memory --namespace=nexus --play-domain=play.example.test
```

The memory store uses the same API rules and starts with empty metadata whenever the process restarts. For durable metadata, provide `NEXUS_DATABASE_URL` and omit `--store=memory`.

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

The MinecraftServer informer reconciles owned `nexus-token-<id>` Secrets for all Lobby CRs, including fleet members, and for player-owned Persistent CRs. They contain `NEXUS_TOKEN` with Ed25519 role `lobby` or `server`, respectively, and subject `server:<id>`. The signed `server_uid` claims bind these tokens to a live CR and invalidate them after deletion or name reuse. Restart pods when changing signing keys so they load the newly issued Secret. Other workloads receive no issued control-plane token.

An issued Persistent token may call GetServer, UpdateServer and StopServer for its own ID. The API checks the stored actor UUID for mutations. The owner may update visibility, MOTD and ordinary membership. A DB-authorized admin member can update visibility or MOTD and request hibernation. The owner can grant or revoke admin membership through a trusted lobby, proxy or web session using `add_admin_member_uuids` and `remove_admin_member_uuids`. Removing ordinary membership also removes the admin grant. The API returns the grants as `Server.admin_member_uuids`. Existing unbound `server:<id>` service tokens retain their original read permissions. An `agent:<id>` token can get its own server. Admin tokens use `admin:<name>` and bypass ownership and plan checks. Hold lobby and admin credentials only in workloads trusted to exercise those permissions.

## Servers and routes

- Creation validates the selected ServerTemplate and its typed settings. A user-facing option can define a default, and the template's `defaultSettings` take precedence. Updates with an empty value remove a setting override. When `defaultSettings` defines that key, the operator's merge restores its configured default.
- Servers get `srv-<8 characters>` IDs and unique DNS slugs. An explicit slug must be available and unreserved. Generated slugs use the display name with a suffix when needed. Each server projects a dedicated `<slug>.<play-domain>` route.
- Owners can update membership, stop or delete servers, and request custom domains. Owners and members can start their server. An authenticated guest can start a sleeping public or unlisted server unless its `wakeOnJoin` setting is `false`. Guest starts share the same per-server cooldown with guest logins. A viewer UUID limits listings to public, owned, or member servers. Private hostname access requires ownership or membership.
- Create and management RPCs durably record desired changes. The control plane submits the MinecraftServer change and retries transient Kubernetes failures. The operator controls status and pod lifecycle. Start requests `Running`. Stop requests `Hibernated` for persistent worlds and `Terminated` for ephemeral games. Delete hides the server from routing and listings immediately, then retires it through the operator before removing its CR and metadata.
- Login through an authorized hostname wakes a hibernated server when its join policy permits. Owner and member logins can wake it even when guest wakes are disabled. A ping can wake it when `lifecycle.wakeOnPing` is enabled and its per-server cooldown has elapsed. IP addresses never trigger hostname wakes. The proxy gets an immediate reply with a boot estimate derived from prior successful boots where available.
- A custom hostname is reserved immediately and becomes routable after DNS returns both the exact verification token in TXT at `_nexus-verify.<hostname>` and a CNAME from the requested hostname to its dedicated route. Pending and verified claims count towards the owner's total custom-domain quota.

### Seed plans

| Plan | Owned servers | RAM per server | Persistent worlds | Custom domains |
| --- | ---: | ---: | --- | ---: |
| free | 1 | 2 GiB | Yes | 0 |
| plus | 3 | 4 GiB | Yes | 3 |
| pro | 10 | 8 GiB | Yes | 10 |

Plans are seeded by the migration and read from PostgreSQL. Limits apply across the player's owned servers. Terminated servers release an ownership slot. Only player-creatable templates and plans that meet the template's minimum rank are available for player creation.

## Queues and events

Queues are identified by game, mode, and preferred region. Each game and mode maps to a `<game>-<mode>` minigame ServerFleet. When the mode is omitted, the service prefers `solo`, then `default`, then the first configured mode alphabetically. A party leader queues the full current roster. A ready server in the preferred region is selected when available, with other regions available as fallback. Within that set the service packs players into the fullest waiting or starting server with room for the full party. The initial assignment sends the whole roster in one `PlayerAssignmentEvent`. The ticket stays active at position zero until every member's unexpired `nexus_players` KV record reports the target `server_id`. Publication retries after one second, then two seconds, then every four seconds for members still missing from that backend. A timeout returns the original ticket to the queue if its overall lifetime remains. A party can be split across backends temporarily while the proxy retries or the queue reassigns it.

When no server can fit a ticket, the control plane sets the fleet's `nexus.jcedeno.us/demand` annotation to the additional server count implied by the unmatched parties. The annotation is a nonnegative base-10 integer. The operator adds it to the fleet buffer subject to `maxReplicas`. The control plane removes the annotation when demand reaches zero.

The control plane creates `nexus_servers` and `nexus_players` JetStream KV buckets with 30-second and 60-second TTLs when absent. It reads server heartbeats from KV and confirms readiness against the MinecraftServer status projection. The durable stats consumer ingests `nexus.match.result`, deduplicates by `(server_id, result_id)` when the result has a stable ID and by deterministic protobuf content for legacy results, and applies stat deltas in the same transaction as the result record.

Lifecycle and party events use the subjects and protobuf messages in `events.proto`. The transaction outbox retries publication across restarts. Subscribers should tolerate duplicates. A separate JetStream subject, `nexus.server.snapshot.delete`, receives requests after explicit deletion of a managed persistent world. The request is JSON with `server_id` and `snapshot_prefix`, where the prefix is `servers/<id>/`.

## Deployment limits

- Run a single active control-plane process per namespace and database. Tickets and seat reservations live in process memory. Replace the active process without overlapping replicas. Server operations, profiles, parties, stats, and the outbox survive PostgreSQL-backed restarts.
- Snapshot deletion requests are durable for 30 days on the default stream. An S3 cleanup consumer is a separate deployment task.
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

Tests use a memory store, a fake Kubernetes client, and embedded JetStream. They exercise authenticated Connect JSON and gRPC, server quotas and authorization, reconciliation after a transient failure, hostname wake policy and DNS verification, matchmaking and fleet demand, party membership, and result aggregation.
