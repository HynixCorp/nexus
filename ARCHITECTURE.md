# Nexus architecture

Velocity gives a player one network entry point while Paper servers come and go behind it. The control plane owns player identities, routes and desired operations. The operator owns MinecraftServer status and pod retirement. These boundaries let a world keep its name, members and save across many pod lifetimes.

## Component map

```mermaid
flowchart LR
    MC[Minecraft client] --> V[Velocity]
    V -->|modern forwarding| P[Paper and NexusCore]
    V --> C[Control plane]
    WEB[Web dashboard] -->|same-origin Connect| C
    CLI[nexusctl] --> C
    P -->|loopback Connect| A[Pod agent]
    P -->|scoped API from lobby or survival| C
    V <--> N[NATS and JetStream KV]
    A --> N
    C <--> N
    C <--> DB[(PostgreSQL)]
    C --> K[Kubernetes API]
    K <--> O[Operator]
    O -->|creates pods| A
    A <--> S[(S3-compatible storage)]
    O -->|reads final manifest| S
    K <--> B[Autoscaler]
    B --> VM[Vultr or Linode workers]
```

The shared Paper image contains the agent, Paper and the first-party plugin jars. Each template selects NexusCore plus its lobby, survival or game plugin. The agent is PID 1, owns the child JVM and prepares writable `/data` and `/tmp` on an otherwise read-only root filesystem. A managed server uses modern Velocity forwarding. With no `NEXUS_SERVER_ID`, NexusCore supplies standalone identity and local status behavior for development. [Pod construction](services/internal/operator/pod.go) · [Paper runtime](deploy/docker/paper-runtime/) · [Java core](platform/paper-core/README.md)

## Server kinds and lifetimes

| CR kind | Creation and availability | End of run |
| --- | --- | --- |
| Lobby | Fleet keeps lobby capacity warm. | Surplus empty lobbies drain and terminate. |
| Minigame | Official game/mode fleet provides joinable instances. | Game reports its result and requests recycle. Fleet replenishes capacity. |
| CustomGame | Host creates a session from a player-creatable game template. | Ephemeral. Game end, idle deadline, explicit stop or maximum lifetime. |
| Persistent | Player-owned survival template uses Snapshot persistence. | Stop or idle requests hibernation. Identity and hostname survive. Explicit deletion retires the world. |
| Limbo | Supported ephemeral kind for a waiting/fallback backend. | Fleet-managed when configured. The base chart provisions no limbo fleet. |

The API uses upper-case protobuf enum names such as `CUSTOM_GAME`. CRs use `CustomGame`. The operator rejects Persistent fleets and invalid kind/persistence combinations. Infrastructure phase tracks Pending, Restoring, Starting, Ready, Draining, Stopping, Hibernating, Hibernated, Failed or Terminated. Independently, the game reports WAITING, STARTING, IN_GAME or ENDING. A Ready server can be mid-match with zero open seats. [Enums](proto/nexus/v1/common.proto) · [Fleet controller](services/internal/operator/fleet.go)

## Snapshot retirement

```mermaid
sequenceDiagram
    participant V as Velocity
    participant C as Control plane
    participant O as Operator
    participant A as Pod agent
    participant P as Paper
    participant S as Object storage
    C->>O: Desired Hibernated via CR (or operator idle decision)
    O->>A: CR drain-requested and new retirement-id
    A-->>P: Heartbeat response requests drain
    P-->>A: Admission closed, gate state in heartbeat
    O->>A: After drain interval, save-request matches retirement-id
    A->>P: Flush and stop JVM
    A->>S: Upload archive, then commit latest.json
    O->>S: Read receipt for pinned pod UID and retirement ID
    alt Matching final or restore-unchanged
        O->>A: Delete pod using UID and resource version
        O->>S: Confirm again after removal
        O->>O: Record snapshot and Hibernated if still desired
    else Missing or mismatched
        O->>O: Retain pod and retry, report Failed if already lost
    end
    V->>C: ResolveHost on eligible ping or authenticated join
    C->>O: Desired Running via CR
    O->>A: Create replacement pod
    A->>S: Fetch manifest and archive, verify size and checksum
    A->>P: Launch Paper
    P-->>A: Fresh heartbeat
    O-->>C: Ready via CR status
    C-->>V: Lifecycle update
    V->>P: Transfer waiting player
```

1. For an idle Persistent world the operator persists desired state Hibernated. Its idle clock starts at the later of last activity and readiness for this run. Occupancy suppresses idle retirement. Explicit stop, termination or a runtime replacement can also require a final save. The operator pins the original pod UID, bucket, prefix, deadline and fresh retirement ID in the CR.
2. The agent watches its CR and tells Paper to close admission. Paper advertises zero slots and reports `metadata["nexus.drainClosed"]="true"` once pending logins settle. For **fleet scale-down**, the agent must observe a fresh closed, zero-player, zero-slot heartbeat for this drain and patch `drain-ack=<retirement-id>`. New occupancy or an active match can cancel surplus retirement. Ordinary snapshot stop proceeds to the save request after the five-second drain interval.
3. The matching `save-request` commits the decision. The agent stops Paper cleanly, uploads the archive, then commits the manifest while the pod still owns its emptyDir. An interrupted restore may reissue the previously committed archive reference as `restore-unchanged`. For a never-initialized world an empty archive marked `uninitialized` preserves initial-only template behavior.
4. The operator reads the pinned manifest itself. Only a final or restore-unchanged receipt for **both** the actual pod UID and this retirement ID authorizes removal. It deletes with UID and resource-version preconditions and checks the manifest again after pod removal. A wake or replacement can proceed after confirmation. If a pod disappears mid-retirement without that receipt, the CR reports Failed and retries verification.
5. Snapshot pods restart failed containers in place. Initialized local data gets an offline recovery save before the next JVM starts. A periodic backup captures Paper and participating plugin stores at a shared save barrier, then uploads the staged archive after saving resumes. The default interval is 900 seconds. Explicit zero disables it. Container restarts retain emptyDir. Losing the pod or node can lose writes since the last committed archive. [Operator reconciliation](services/internal/operator/server.go) · [Agent lifecycle](services/internal/agent/run.go) · [Recovery guide](docs/operator.md)

### Object storage

The default prefix is `servers/<id>/`. Under it, `snapshots/<RFC3339 timestamp>.tar.zst` holds the compressed archive. `latest.json` is its commit record. Readers verify size and SHA-256 of the compressed stream on restore before promoting staged files. A known snapshot sets `NEXUS_REQUIRE_SNAPSHOT=true` on replacement, so a missing manifest fails startup. Default retention is five archives. Template objects use keys from the template's files list, for example under `templates/` or `maps/`. The archive excludes runtime caches and plugin jars and clears the modern forwarding secret in Paper's configuration. [Archive rules](docs/agent.md) · [Manifest implementation](services/internal/agent/snapshot.go)

| Manifest field | Meaning |
| --- | --- |
| `key`, `size`, `sha256`, `created_at` | Archive object key, compressed bytes, hex digest, UTC timestamp. Legacy archives can be restored with these fields. |
| `pod_uid`, `retirement_id`, `kind` | Receipt for the managed pod and, on requested retirement, that attempt. `periodic` includes recovery backups. `final` and `restore-unchanged` can authorize retirement. |
| `uninitialized` | Optional boolean for a saved, still-uninitialized world. |

`status.lastSnapshot` and the `last-snapshot` annotation use the CR SnapshotRef spelling (`sizeBytes`, `time`). The object-store manifest uses `size`, `created_at`. Explicit world deletion records a durable `snapshot_cleanups` row bound to the world's original store; a leader-only control-plane worker purges every object version under `servers/<id>/` and retries with backoff until done. New hosted servers use 128-bit ids (`srv-` + 26 chars) that are never reissued, so `servers/<id>/` is the world's storage incarnation (legacy 8-char ids stay valid). The control plane keeps charging quota until the operator's `RetirementConfirmed` condition is True for the current generation. [SnapshotRef](services/api/v1alpha1/minecraftserver_types.go) · [Control plane](docs/controlplane.md)

## Routing and wake

Base and wildcard DNS lead to the same Velocity edge. The control plane projects a dedicated `<slug>.<play-domain>` route for a hosted server. A custom hostname becomes routable after both a matching TXT at `_nexus-verify.<hostname>` and a CNAME to that dedicated route. An unverified claim holds the name for a 72-hour lease. A claim on a name another server holds is filed as a challenge, and DNS proof decides which server keeps it. Verified routes are rechecked every 6 hours and return to unverified claims after three definitive mismatches. The owner sees pending claims, challenges and plan-paused domains in `Server.pending_domains`, which public projections and lifecycle events omit. Bare IPs and base network names bypass host wake at the proxy. [Leases](docs/controlplane.md#custom-domain-leases)

For a dedicated or verified hostname, Velocity calls `ResolveHost`. Private access requires the owner or a member. A ping may wake a hibernated accessible server with `wakeOnPing` enabled. An authenticated owner or member can wake on login. Public and unlisted worlds allow authenticated guest wakes unless `wakeOnJoin=false`. Guest login and guest StartServer share a per-world cooldown, independent of the ping cooldown (both default to one minute). A waking response carries an ETA. The proxy holds the player in a waiting lobby, then transfers on readiness. With no waiting backend it gives the player the ETA. A newer player routing choice supersedes a pending transfer. [Host resolver](services/internal/controlplane/hosts.go) · [Proxy routing](docs/proxy.md)

**Plans and entitlements.** A billing plan change reconciles the owner's servers and domains in the same transaction, and every start and wake path (owner or member start, guest start, login wake, ping wake) reconciles again before waking. Servers beyond the plan's slots, memory, template rank or region are hibernated or terminated and tagged `over-quota`; StartServer then returns `failed_precondition` and hostname wakes are refused. Custom domains beyond the limit stay reserved but stop routing. Nothing is deleted, and an upgrade or a freed slot clears the marks. Public projections keep the `over-quota` tag so directories can show a paused badge. [Plan changes](docs/controlplane.md#plan-changes)

Velocity selects the least occupied eligible Ready lobby, preferring its configured fleet/game, and skips lobbies at soft capacity. Fallbacks are other eligible lobbies, a Ready limbo with room, then configured static backends. The proxy waits for event subscriptions and reconciles its registry on reconnect and periodically.

## Matchmaking and results

The base chart runs one control-plane replica. The matchmaker serializes queue changes through the store. With PostgreSQL it persists ordered tickets, assignment deadlines, retry state and seat reservations across process restarts. The development memory store loses them on restart. A party leader enqueues the current roster for a game and mode. The matchmaker combines fresh server KV data with catalog readiness, prefers the requested region and packs the party into the fullest waiting or starting instance with enough unreserved seats. When no candidate fits, it computes additional fleet demand. The operator counts starting capacity toward the target and caps creation at maxReplicas.

The matchmaker commits the reservation before publishing the assignment and leaves the ticket active at position zero. Each receiving proxy looks up the authoritative backend and checks readiness and each local player's access. It writes location on switch. The matchmaker waits for **every member's unexpired player KV entry** to name the target. Seats remain accounted for until the heartbeat reflects arrivals or the reservation expires. Missing members receive retries after one second, two seconds, then every four seconds. The default reservation lasts 15 seconds. On timeout a still-live ticket requeues within its overall five-minute default lifetime. [Assignment sequence](docs/architecture/matchmaking.md) · [Matchmaker](services/internal/controlplane/matchmaking.go)

Game API freezes a match UUID, completion time and result payload, retries local delivery and bounds the time recycle waits for acknowledgment. The agent sends the report to the control plane with its current server-bound workload token. The control plane verifies the current MinecraftServer UID and token generation, the template and mode, and every participant's proxy-observed presence during the match. It signs the admitted payload and waits for a JetStream PubAck on `nexus.match.verified.<server-id>`. A pod lost before the plugin's outbox receives an acknowledgment can still lose the result. The stats consumer commits player deltas, verified participation and the result receipt in one transaction, deduplicated by server and `MatchResult.result_id`. [Game API](platform/game-api/README.md) · [Match intake](services/internal/controlplane/match_intake.go)

### Matchmaking roster delivery to Paper

Matchmaking assignments carry the full party, game and mode, including when a retry targets only members still on another backend. After a successful authorized transfer, Velocity sends that roster to each named player connection on `nexus:assignment` with an increasing delivery sequence. Velocity consumes incoming messages on the channel. A game can subscribe through `MatchAssignments` on a private, modern-forwarded Paper server. It checks the backend, mode, recipient and sequence. Games decide how to form teams from the complete party and can host multiple matches on one backend. [Proxy routing](docs/proxy.md#routing-and-recovery) · [Paper subscription](platform/game-api/src/main/java/us/jcedeno/nexus/game/assignment/MatchAssignments.java)

## Placement and cloud burst

All game pods prefer `pool=dedicated` with weight 100 and tolerate the burst NoSchedule taint. Lobbies also prefer different hosts. Placement can require a specific NodePool, region or additional node labels. A player may request a region only from the placement catalog (`NEXUS_REGION_PLANS`, chart `controlplane.regionPlans`) and only when their plan meets that region's minimum plan. Admin tokens can place a server anywhere. PriorityClasses descend from `nexus-lobby` to `nexus-minigame`, `nexus-persistent` and `nexus-free`. The survival template explicitly selects the free priority class.

When enabled, the autoscaler accounts for free allocatable CPU and memory and outstanding VM reservations before buying a compatible Vultr or Linode worker for unschedulable game pods. It ranks eligible pools by configured hourly cost and then name, subject to pool and global node/spend caps. Cloud-init enrolls the worker over Tailscale or configured WireGuard. Empty workers above the minimum can drain after their pool delay. Static pools inventory owned machines. The base chart leaves cloud pools and the autoscaler disabled. [Topology](docs/architecture/deployment.md) · [Planner](services/internal/autoscaler/planner.go) · [Cost model](docs/cost-model.md)

## API and data contracts

Service paths are `/nexus.v1.<Service>/<Method>`. Java clients use unary Connect with protobuf. The control-plane listener supports Connect and gRPC. AgentLocalService is a separate, pod-local listener. Moderation mounts alongside networking. Browser auth and billing routes require web configuration, and checkout additionally requires the Stripe integration. [Service registration](services/cmd/controlplane/extensions.go)

| Service and schema | Methods |
| --- | --- |
| [AgentLocalService](proto/nexus/v1/agent.proto) | `Identify`, `Heartbeat`, `ReportMatchResult`, `RequestShutdown` |
| [AuthService](proto/nexus/v1/auth.proto) | `BeginMicrosoftLogin`, `CompleteMicrosoftLogin`, `CreateLinkCode`, `RedeemLinkCode`, `GetSession`, `Logout`, `ResolveMinecraftPlayer` |
| [BillingService](proto/nexus/v1/auth.proto) | `GetBillingStatus`, `CreateCheckout` |
| [MatchmakingService](proto/nexus/v1/matchmaking.proto) | `Enqueue`, `Dequeue`, `GetQueues`, `GetTicket` |
| [ModerationService](proto/nexus/v1/moderation.proto) | `IssuePunishment`, `RevokePunishment`, `GetActivePunishments`, `History`, `FindAlts`, `CreateReport`, `ListReports`, `ClaimReport`, `ResolveReport`, `SendStaffChat` |
| [PlayerService](proto/nexus/v1/player.proto) | `GetProfile`, `TouchProfile`, `GetStats`, `Leaderboard`, `GetParty`, `InviteToParty`, `AcceptPartyInvite`, `LeaveParty`, `SetPlayerRoles`, `ListStaff`, `GetPlayerRoles` |
| [ServerService](proto/nexus/v1/server.proto) | `CreateServer`, `GetServer`, `ListServers`, `UpdateServer`, `StartServer`, `StopServer`, `DeleteServer`, `ResolveHost`, `AddCustomDomain` |
| [TemplateService](proto/nexus/v1/template.proto) | `ListTemplates` |

PostgreSQL persists servers, members (including delegated admins), hostname claims and leases, templates, players, network roles (`player_roles`) and their audit log (`player_role_changes`), plans, parties, invites, matchmaking tickets and reservations, match results, stats, wakes, desired operations, snapshot cleanups and the event outbox. Moderation maintains its audit, punishments, reports and outbox. Optional web services store challenges and Stripe bindings. The memory store supports disposable development. [Control-plane migrations](services/migrations/) · [Moderation migrations](services/internal/moderation/migrations/) · [Web auth](services/internal/webauth/) · [Billing](services/internal/billing/)

### NATS subjects and JetStream

| Subject | Payload and use |
| --- | --- |
| `nexus.server.lifecycle` | ServerLifecycleEvent, catalog creation, phase/update or deletion. |
| `nexus.server.heartbeat.<id>` | ServerHeartbeatEvent, agent's roster, slots, metrics, game state and address. |
| `nexus.player.assign`, `nexus.player.message` | PlayerAssignmentEvent requests transfers, PlayerMessageEvent targets UUIDs. |
| `nexus.player.roles` | PlayerRolesEvent after `SetPlayerRoles` changes a player's roles, published by the control-plane outbox. Velocity and Paper re-read the online player's roles and reapply the permission bundle. |
| `nexus.broadcast`, `nexus.party.<party_id>` | BroadcastEvent targets the network or selected servers. PartyEvent carries invite, join, leave, disband or warp. |
| `nexus.match.verified.<id>` | Control-plane-signed MatchResultEvent, retained for seven days in NEXUS_VERIFIED_MATCH_RESULTS. The stats, economy, progression and guild XP consumers each verify the signature and use an independent durable consumer. |
| `nexus.match.result.<id>`, `nexus.match.result` | Legacy transport retained for older agents during a rollout. The stats and reward consumers read the verified stream. |
| `nexus.moderation.punishment`, `nexus.moderation.report`, `nexus.moderation.staff-chat` | PunishmentEvent, ReportEvent and StaffChatEvent, published by the moderation outbox. |
| `nexus.server.snapshot.delete` | JSON with `server_id` and `snapshot_prefix`. Default NEXUS_SNAPSHOT_DELETIONS stream retains requests for 30 days. |

Other listed event payloads use binary protobuf. Core event delivery requires a connected subscriber. Retried outbox events can arrive more than once. The control plane creates missing KV buckets with history 1. [Event schema](proto/nexus/v1/events.proto) · [Moderation schema](proto/nexus/v1/moderation.proto) · [Broker provisioning](services/internal/controlplane/nats.go)

| KV bucket | Key → value | Who owns freshness |
| --- | --- | --- |
| `nexus_servers` | Server ID → ServerHeartbeatEvent, TTL 30s | Agent writes the Paper heartbeat, normally every 5s. |
| `nexus_players` | Player UUID → PlayerLocation, TTL 60s | Proxy claims on login, updates on switch, refreshes by default every 20s and records departure conditionally. Revision checks and `session_started_at` plus `session_id` fence stale writers across proxies. |

**Bundled NATS role permissions.** Each row also permits reply inbox subscriptions. The chart grants individual JetStream API, flow-control and KV subjects needed for the operations shown. [Exact allowlists](deploy/helm/nexus/templates/_nats.tpl)

| Broker user | Publish Nexus events | Subscribe Nexus events | JetStream / KV |
| --- | --- | --- | --- |
| controlplane | `nexus.>` | `nexus.>` | Provision streams/buckets, watch both buckets, write both, consume and acknowledge results. |
| proxy | Assignment, broadcast, party, staff chat | Assignment, player message, role changes, broadcast, party, lifecycle, all moderation | Watch/read servers, read/write players. |
| agent | Heartbeats and match results | Reply inbox, role changes | Server stream info and server KV writes. |
| lobby | Heartbeats | Heartbeats, lifecycle, assignments, role changes | Watch/read/write servers, read players. |

The shared broker login permits role-wide heartbeat and legacy match publication. The verified match stream uses control-plane admission with workload authentication independently of the broker login. The opt-in per-server mode (`nats.perServer.enabled`) scopes direct broker publication: each MinecraftServer gets an owned `nexus-nats-server-<id>` Secret, the workload logs in as `nexus-server-<id>`, and the broker forwards the login to the control plane through a NATS auth callout. The control plane checks the password against the live server and returns a grant limited to that server's heartbeat subject, its `nexus.match.result.<id>` subject, its `nexus_servers` key, its reply inbox and the public `nexus.player.roles` subject. Static broker users bypass the callout. With `auth.paperModeration`, the shared `agent` and `lobby` users and eligible per-server logins may also subscribe to `nexus.moderation.punishment` and `nexus.moderation.report`, and moderation-enabled Minigame and CustomGame servers receive a server-scoped control-plane token for the two moderation RPCs. [Per-server auth](services/internal/controlplane/nats_auth.go) · [Paper moderation](platform/paper-core/src/main/java/us/jcedeno/nexus/core/moderation/PaperModeration.java) · [Pod credentials](services/internal/operator/credentials.go) [Paper moderation](platform/paper-core/src/main/java/us/jcedeno/nexus/core/moderation/PaperModeration.java) · [Pod credentials](services/internal/operator/credentials.go)

### Kubernetes contracts

Group `nexus.jcedeno.us/v1alpha1` contains namespaced MinecraftServer (`mcs`, `mcserver`), ServerFleet (`mcf`), ServerTemplate (`mct`) and cluster-scoped NodePool (`np`). The control plane submits desired server state and fleet demand. The operator writes MinecraftServer and ServerFleet status and emits validation events for ServerTemplate. The autoscaler owns NodePool status. [Types and constants](services/api/v1alpha1/) · [CRD schemas](deploy/helm/nexus/crds/)

| Metadata under `nexus.jcedeno.us/` unless noted | Writer and meaning |
| --- | --- |
| `server-id`, `kind`, `game-type`, `fleet`, `owner` | Workload identity and selectors. Fleet and owner labels are conditional. |
| `pool`, `node-pool`, `topology.kubernetes.io/region` | Node capacity class (dedicated/burst), named pool, region. Burst taint is `nexus.jcedeno.us/burst=true:NoSchedule`. |
| `last-activity`, `agent-state`, `game-state`, `players` | Agent observations. Online activity patches are spaced by 60s and changing player/game observations by 5s. |
| `last-snapshot`, `shutdown-requested`, `drain-ack` | Agent reports snapshot reference, recycle request, or fresh empty/closed acknowledgment for a particular retirement. |
| `retirement-id`, `drain-requested`, `save-request` | Operator identifies the retirement, requests closure, then authorizes the snapshot agent to stop and commit. |
| `force-update` | Explicit opt-in to runtime replacement during occupancy or a match. Snapshot receipt remains required. |
| `demand` | Control plane writes a nonnegative count of additional joinable fleet servers above buffer, clears it at zero. |
| `allocatable-millicpu` | NodePool's allocatable CPU estimate for burst planning. |

Internal reconciliation metadata includes `retirement`, `policy-stop`, `fleet-scale-down`, failure and retry fields, pod hashes and launch image, `controlplane-managed`, `controlplane-operation`, `snapshot-issuer` and `cordoned-by-pool`. Controllers maintain these across retries. [Operator](services/internal/operator/) · [Control plane](services/internal/controlplane/) · [Autoscaler](services/internal/autoscaler/)

### Managed pod environment

Within each table cell, names following **NEXUS_** all carry that prefix. Settings are strings, merged with server overrides taking precedence over template defaults. The operator reserves its identity and credential variables. The agent removes AWS keys and the forwarding secret from the child JVM environment. [Environment construction](services/internal/operator/pod.go) · [Additional agent options](docs/agent.md)

| Variables | Interpretation |
| --- | --- |
| **NEXUS_** SERVER_ID, SERVER_KIND, GAME_TYPE, TEMPLATE, REGION, FLEET, OWNER_UUID, DISPLAY_NAME | Stable identity and presentation. |
| **NEXUS_** MAX_PLAYERS, MEMORY_MB, SETTINGS, PLUGINS, TEMPLATE_FILES | Capacity, container memory budget in MiB, JSON settings, comma-separated packaged jar names and JSON array of template sources/destinations. `JAVA_TOOL_OPTIONS` configures the JVM. |
| **NEXUS_** CONTROLPLANE_URL, TOKEN, NATS_URL, AGENT_URL, VELOCITY_SECRET | Platform endpoints, optional service credential and modern forwarding key. Agent RPC defaults to loopback. |
| **NEXUS_** PERSISTENCE_MODE, SNAPSHOT_PREFIX, BACKUP_INTERVAL_SECONDS, RETAIN_SNAPSHOTS, REQUIRE_SNAPSHOT | Archive policy, retention and restore guard. |
| **NEXUS_** IDLE_TIMEOUT_SECONDS, MAX_LIFETIME_SECONDS, TERMINATION_GRACE_PERIOD_SECONDS | Operator lifecycle deadlines and shutdown budget (600s Snapshot, 30s Ephemeral). Explicit zero disables idle/lifetime deadlines. |
| **NEXUS_** S3_ENDPOINT, S3_BUCKET, S3_REGION, TEMPLATE_AWS_ACCESS_KEY_ID, TEMPLATE_AWS_SECRET_ACCESS_KEY | Storage selection and optional read-only template identity. Snapshot identity uses unprefixed `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`. |
| **NEXUS_** POD_UID, POD_IP, POD_NAMESPACE | Downward API supplies the receipt identity, advertised backend IP and CR namespace. |

## Identity and trust

- Service requests use Ed25519 JWT bearer tokens. Trusted `proxy` and `lobby` roles act for connected players. A replica uses `proxy:<id>` or the supported shared `proxy:*`. Agent reads are scoped by `agent:<id>`. Administrative operations trust `admin:<name>`. API-issued Lobby, Minigame, CustomGame and player-owned Persistent credentials include `sub=server:<id>` and the CR's `server_uid`. Current-CR checks bind issued credentials to that incarnation. Issued workload tokens expire after `auth.workloadTokenTTL` (24h default) and are renewed in the Secret at half-life. Each carries a revocation generation checked against the MinecraftServer: replacing the Secret retires earlier tokens, hibernation retires the token the last pod used, and tokens are refused while the server is Hibernated or Terminated. When the token is mounted as a file, the agent relays Paper's control-plane calls on its loopback listener and signs each one with the newest token, so Paper itself holds no token. [Service authorization](services/internal/controlplane/service.go) · [Issuer](services/internal/controlplane/credentials.go) · [Agent relay](docs/agent.md)
- The world credential can read its server, change visibility/MOTD and request sleep, only for an owner or admin actor that the proxy reports as present on that world. It can never change the roster: member and admin changes require a trusted lobby/proxy role, a web player session or an admin caller. A current member named in `Server.admin_member_uuids` can manage visibility, MOTD and sleep. Removing membership also removes the admin grant. Plan, ownership and template checks run in the control plane. [Server management](services/internal/controlplane/servers.go)
- Each managed agent uses a per-server ServiceAccount and Role scoped to get/watch/patch its named MinecraftServer. The chart's fail-closed ValidatingAdmissionPolicy constrains agent updates to the seven report annotations above and protects spec, status, labels, owner references and finalizers. NetworkPolicy limits game ingress to Velocity on 25565 and monitoring on 9101. Enforcement requires a supporting cluster and CNI. [Admission policy](deploy/helm/nexus/templates/admission-policy.yaml) · [Game network policy](deploy/helm/nexus/templates/networkpolicy.yaml)
- Velocity can check active bans at login and transfer. Paper can check mutes during chat and file reports with an appropriate backend credential. Both client integrations are opt-in. Staff actions require admin/moderator credentials, or a dedicated moderator credential on a trusted proxy that checks the player's command permission. The API ranks actor and target from stored profile roles (operator credential > `owner` > `admin` > `senior_moderator` > `moderator` > `helper` > player) and is strict: a staff player acting through the proxy holds only the rank of their roles, so a player without a staff role is refused whatever a permission plugin granted, and each action has a least rank (helpers warn, kick and mute up to 24 hours; bans need a moderator; IP-digest bans a senior moderator). A punishment against an equal or higher rank is refused, and revocation needs the issuing rank. `CreateReport` limits each reporter to 5 reports per rolling 10 minutes and one per target, server and category per 30 minutes. IP associations use keyed hashes. Reports and shared-IP leads are staff data. [Moderation](docs/moderation.md)
- **Network roles.** One catalog, [`platform/client/src/main/resources/nexus/roles.json`](platform/client/src/main/resources/nexus/roles.json), defines the roles `owner`, `admin`, `senior_moderator`, `moderator`, `helper` (staff, ranked) and `media`, `host`, `builder`, with display prefixes, inherited in-game permission bundles and grant rules. Velocity grants the bundle through a permission function that defers every other node to the previously installed one (LuckPerms or the default). Paper attaches it with one `PermissionAttachment` per player where it holds a control-plane credential, and shows the highest role's prefix in chat and the tab list. A server can override names, prefixes and nodes from its plugin folder. Roles change only through `SetPlayerRoles`: an operator credential sets anything (bootstrapping the first owner), `owner` grants `admin` and below, `admin` grants every role below `admin`, `senior_moderator` grants `helper`, and nobody changes their own roles or those of a player at or above their rank. Every change is audited and announced on `nexus.player.roles`, so bundles refresh without a relog, with a periodic re-read as fallback. The control plane's rules (`services/internal/platform/roles`) and the dashboard keep copies of the role IDs, ranks and grants that tests check against the catalog. [Network roles](docs/roles.md)
- The dashboard exchanges a private, single-use lobby `/link` code (five minutes) or an optional Microsoft/Xbox/Minecraft login for a 30-minute HttpOnly player session. Same-origin browser operations derive their actor from the session. Optional Stripe checkout uses provider-configured prices and signed webhooks to reconcile entitlement. [Sign-in sequence](docs/architecture/sign-in.md) · [Web auth](services/internal/webauth/) · [Billing](services/internal/billing/)

### Secrets and consumers

| Default Secret | Consumer and boundary |
| --- | --- |
| `nexus-jwt`, `nexus-web-jwt` | Separate service and web Ed25519 signing keys in `private-key.pem`. Control plane only. |
| `nexus-postgres`, `nexus-postgres-auth` | Control-plane DSN (`dsn`) and optional CNPG bootstrap username/password. |
| `nexus-runtime`, `nexus-proxy-token` | Shared modern forwarding key `NEXUS_VELOCITY_SECRET`, and Velocity's distinct `NEXUS_TOKEN`. |
| `nexus-token-<id>` | CR-owned Secret holding `NEXUS_TOKEN` with an expiry and revocation generation, renewed at half-life. Issued for Lobby, Minigame, CustomGame and player-owned Persistent workloads. Match reporting is available to game workloads independently of game reads and moderation. The agent reads it from a projected file and relays Paper's calls. After a configurable wait (60s default), a missing control token permits degraded startup. Other kinds receive no control-plane token. |
| `nexus-nats-server-<id>` | With `nats.perServer.enabled`, the server's broker login (`nexus-server-<id>`) and URL, authorized per login by the control plane's auth callout. |
| `nexus-nats-{controlplane,proxy,agent,lobby}` | One Secret per broker role. `NEXUS_NATS_URL` identifies the authenticated endpoint. Bundled NATS also reads `password`. Lobby uses its own role. |
| `nexus-snapshot-<id>` | Snapshot pod gets writer keys for this world. Missing keys keep it Pending. MinIO/B2 issuers restrict access to its prefix. Deletion finalization revokes provider credentials. |
| `nexus-template-reader`, `nexus-snapshot-reader` | Read-only AWS key pairs for S3-backed template files and for operator manifest verification, respectively. Operator can also use its AWS credential chain. |
| `nexus-b2-admin`, `nexus-minio-admin`, `nexus-snapshot-writer` | Issuance inputs, separate from game pods. External issuance defaults to disabled. Explicit `shared` mode copies the same writer credentials into world Secrets. |
| Provider and bootstrap Secrets named by NodePool | Provider API token/firewall and k3s join/overlay material. Restrict NodePool and Secret writers to infrastructure administrators. |

Storage key pairs use `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY` in the Secret. Dashboard integrations and delegated moderation use separately configured credentials. [Chart keys and overrides](deploy/helm/nexus/README.md) · [Deployment](docs/deployment.md)

### Network listeners

| Listener | Default TCP port and audience |
| --- | --- |
| Velocity / Paper | 25565 on the edge / 25565 privately on each backend. Velocity metrics on 9090. |
| Control plane | 8080 Connect, `/healthz`, `/readyz`. Metrics on 9090. Route enabled web endpoints through the dashboard origin. |
| Managed agent | 127.0.0.1:9100 AgentLocalService. Pod port 9101 exposes health, readiness and metrics. |
| Operator / autoscaler | Metrics on 8080 / 9090 respectively. Both use 8081 for health/readiness. |
| Data services | NATS clients 4222, bundled broker monitoring 8222, PostgreSQL 5432, dev MinIO S3 9000. |
| Cluster | Private k3s API 6443. Overlay and kubelet access requirements are in the [infrastructure guide](docs/infrastructure.md). |

## Module ownership

| Path | Responsibility |
| --- | --- |
| `proto/nexus/v1`, `services/gen`, `platform/protocol` | Wire contracts, generated Go bindings and Gradle-generated Java messages. |
| `platform/client`, `platform/paper-core` | Java Connect/NATS clients, the network role catalog, and common plugin services, scheduling, menus, MiniMessage, heartbeat, admission and role permissions. |
| `platform/game-api`, `platform/testing` | Minigame lifecycle, participants, result handling and Java test support. |
| `games/{uhc,meetup,hungergames,skywars,fightclub}` | Each game owns its rules, config, language resources and plugin. |
| `lobby`, `servers/survival`, `proxy/velocity` | Lobby discovery, hosting and queues / persistent-world controls / edge routing, sessions and moderation. |
| `services/api/v1alpha1`, `services/internal/platform` | Shared CRDs and Go platform primitives. |
| `services/internal/{controlplane,webauth,billing,moderation}`, `services/migrations` | API, catalog, matchmaking, identity, payments, enforcement and durable state. |
| `services/internal/{operator,agent,autoscaler,nexusctl}`, `services/cmd` | Controllers, runtime supervisor, cloud capacity, administration CLI and binary entrypoints. |
| `web`, `tools/bots`, `tests/e2e` | Browser dashboard, headless multiplayer fixtures, Kubernetes integration fixtures. |
| `deploy/{docker,helm,local,terraform,ansible}` | Runtime images, cluster release, laptop fixtures, infrastructure provisioning and bootstrap. |
| `build-logic`, `gradle`, `.github/workflows` | Shared JVM conventions, pinned build inputs and CI/release automation. |

Paper code samples Bukkit state on the main thread and performs remote work asynchronously. Marshal UI and game mutations back to the server thread. Public API or CRD changes require coordinated consumers and regenerated bindings or manifests. [Contributing](CONTRIBUTING.md) · [Shared working tree protocol](AGENTS.md)
