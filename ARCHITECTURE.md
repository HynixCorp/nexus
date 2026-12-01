# Nexus architecture

Nexus is a Minecraft network platform built to be **cheap to run, easy to operate, and easy to contribute to**.
Official minigames (UHC, UHC Meetup, Hunger Games, SkyWars, FightClub), player-owned persistent worlds
("survival" servers that sleep in S3 and wake on demand), and player-hosted custom games all run on the same
Kubernetes-based substrate: owned dedicated machines first, cloud VMs (Vultr / Linode) only when demand bursts.

> This file is the **contract** between components. Change it deliberately (and update every consumer).

## 1. Component map

```
                 *.play.<domain>  (wildcard DNS)        play.<domain>
                          │                                   │
                 ┌────────▼───────────────────────────────────▼────────┐
                 │  Velocity proxies (proxy/velocity, N replicas)       │
                 │  host routing · wake-on-join · lobby balancing ·     │
                 │  matchmaker assignments · party warp · MOTD for      │
                 │  sleeping servers                                     │
                 └───┬──────────────┬──────────────┬────────────────────┘
          Connect API│        NATS  │ events       │ Minecraft (modern forwarding)
     ┌───────────────▼───┐   ┌──────▼──────┐   ┌───▼─────────────────────────────────┐
     │ controlplane (Go) │◄──┤ NATS + JS KV├──►│ Game pods: nexus-agent (PID 1) +    │
     │ API · matchmaker · │   └─────────────┘   │ Paper 26.3 + nexus-core + 1 plugin  │
     │ plans/quotas ·     │                     │ (lobby | uhc | meetup | hg | ...)   │
     │ DNS/custom domains │                     └───▲─────────────────────────────────┘
     └──────┬────────────┘                         │ creates/deletes pods, PVC-less
            │ writes CRs (desired state)           │
     ┌──────▼──────────────┐   ┌─────────────────┐  │      ┌──────────────────────┐
     │ operator (Go)        ├──►│ Kubernetes (k3s) ├──┘      │ S3 (R2/B2/MinIO)     │
     │ MinecraftServer,     │   │ dedicated nodes  │◄────────┤ snapshots · maps ·   │
     │ ServerFleet,         │   │ + burst nodes    │  agent  │ templates            │
     │ ServerTemplate       │   └────────▲─────────┘         └──────────────────────┘
     └──────────────────────┘            │ joins via Tailscale/WireGuard
     ┌──────────────────────┐            │
     │ autoscaler (Go)       ├────────────┘ provisions/deletes VMs (NodePool CRD)
     │ Vultr · Linode · static│
     └──────────────────────┘
     Postgres (durable metadata) · Prometheus/Grafana (metrics) · Loki (logs)
```

| Path | Language | Owns |
|---|---|---|
| `proto/` | protobuf | API + event contract (buf). Generated Go in `services/gen`, Java in `:platform:protocol` |
| `platform/protocol` | Java | Generated protobuf classes (`us.jcedeno.nexus.proto.v1`) |
| `platform/client` | Java | `ControlPlaneClient`, `AgentClient`, `NexusEvents` (Connect over java.net.http, NATS) |
| `platform/paper-core` | Java | **nexus-core** Paper plugin on every server: menus, dialogs, sidebar, commands, i18n, heartbeat/status bridge |
| `platform/game-api` | Java | Minigame framework (phases, participants, teams, spectators, kits, loot, worlds) shaded into games |
| `proxy/velocity` | Java | Velocity plugin |
| `lobby/` | Java | Lobby plugin: server browser, create/manage servers, minigame selector, queues |
| `games/*` | Java | One plugin per minigame |
| `services/` | Go (single module) | `cmd/{controlplane,operator,agent,autoscaler,nexusctl}`, `api/v1alpha1` CRDs, `internal/*` |
| `deploy/` | Helm/Terraform/Ansible/Docker | Images, charts, cluster bootstrap, DNS, local dev environment |

## 2. Server kinds & lifecycles

| Kind | Example | Created by | Persistence | Ends when |
|---|---|---|---|---|
| `LOBBY` | lobby-7f3k | `ServerFleet lobby` | Ephemeral | scaled down |
| `MINIGAME` | skywars-x9a2 | `ServerFleet <game>-<mode>` | Ephemeral | game ends → `RequestShutdown` → pod deleted, fleet backfills |
| `PERSISTENT` | steve's survival | player via lobby/API | Snapshot (S3) | never; **hibernates** when idle, **wakes** on ping/join |
| `CUSTOM_GAME` | private UHC | player via lobby | Ephemeral | game ends / idle / max lifetime |
| `LIMBO` | waiting room | fleet | Ephemeral | — |

Infra phase (`ServerPhase`): `PENDING → RESTORING → STARTING → READY → (DRAINING) → STOPPING|HIBERNATING → HIBERNATED|TERMINATED`.
Game state (`GameState`): `WAITING → STARTING → IN_GAME → ENDING` (reported by the game via nexus-core).

### 2.1 Hibernation (persistent servers)
1. The agent patches `nexus.jcedeno.us/last-activity` on its MinecraftServer while players are online. The **operator**
   (single lifecycle decision maker) sees it older than `lifecycle.idleTimeoutSeconds`, or the control plane calls
   `StopServer` (sets `desiredState=Hibernated`).
2. Operator marks phase `HIBERNATING` and deletes the pod with a long grace period (`terminationGracePeriodSeconds: 600`).
3. Agent (SIGTERM handler): `save-all flush` → `stop` via stdin → waits for JVM exit → `tar | zstd` `/data` (excluding caches/logs/plugins jars) → uploads `servers/<id>/snapshots/<RFC3339>.tar.zst` → writes `servers/<id>/latest.json` → prunes to `retainSnapshots` → exits 0.
4. Operator observes pod gone + new `latest.json`/status snapshot → phase `HIBERNATED`.

### 2.2 Wake-on-ping / wake-on-join (dedicated DNS)
- Every server gets `<slug>.play.<domain>` (wildcard DNS → proxies). Verified custom domains CNAME to that.
- **Ping**: proxy `ProxyPingEvent` → `ResolveHost{hostname,is_ping}`. If hibernated and `wakeOnPing`, the control plane wakes it (rate limited per server; pings by raw IP never wake anything, which filters scanners). MOTD shows `💤 Sleeping — join to wake` / `⏳ Starting… ~20s`.
- **Join**: `ResolveHost{is_login}` always wakes if the player may access it. The player is sent to a lobby with a boss bar (“Starting <name>… restoring world”) and auto-transferred when `nexus.server.lifecycle` reports `READY`. If no lobby exists the player is disconnected with an ETA.
- Boot: operator creates the pod → agent `RESTORING` downloads `latest.json` snapshot → renders configs → starts Paper → `READY` when the plugin's first heartbeat arrives.

### 2.3 Minigames, matchmaking, load balancing
- Each public game/mode has a `ServerFleet` (e.g. `skywars-solo`) with `buffer` joinable servers kept warm.
- Players queue via lobby NPC/menu/`/play <game> [mode]` → `MatchmakingService.Enqueue` (parties queue together).
- Matchmaker (control plane) reads live state from KV `nexus_servers` and assigns tickets to the fullest joinable server (packing ⇒ faster game starts); publishes `PlayerAssignmentEvent` on `nexus.player.assign`; proxies holding those players connect them.
- No joinable capacity → matchmaker bumps the fleet; operator creates servers; autoscaler adds nodes if pods are unschedulable.
- Lobby balancing: proxy sends new players to the least-loaded `READY` lobby below `softCapacity`.

### 2.4 Scheduling & cloud burst (cheap by default)
- Nodes are labelled `nexus.jcedeno.us/pool=dedicated|burst`. Burst nodes carry taint `nexus.jcedeno.us/burst=true:NoSchedule`.
- Game pods get `preferredDuringScheduling` affinity for `dedicated` and a toleration for `burst` ⇒ dedicated is filled first.
- `autoscaler` watches unschedulable game pods, picks the cheapest `NodePool` satisfying placement (region/pool), creates a VM with cloud-init that installs Tailscale + k3s agent (labels/taints from the NodePool), and deletes VMs that are empty for `scaleDownAfterSeconds`. Players may pin a premium server to a region/pool (`placement.nodePool`).
- PriorityClasses: `nexus-lobby` > `nexus-minigame` > `nexus-persistent` > `nexus-free` (free persistent worlds are preempted first).

## 3. Contracts

### 3.1 APIs
- Control plane: Connect protocol (gRPC-compatible) on `:8080`, services in `proto/nexus/v1`. Java clients call unary RPCs as
  `POST /nexus.v1.<Service>/<Method>` with `Content-Type: application/proto`. Health `GET /healthz`, readiness `GET /readyz`,
  metrics `:9090/metrics`.
- Agent: `AgentLocalService` on `127.0.0.1:9100` (Connect), probes/metrics on `:9101` (`/healthz`, `/readyz`, `/metrics`).
- Auth: `Authorization: Bearer <token>`. Tokens are signed by the control plane (Ed25519 JWT) with claims
  `sub` (`server:<id>`, `proxy:<id>`, `agent:<id>`, `admin:<name>`) and `role` (`server`, `lobby`, `proxy`, `agent`, `admin`).
  Player actions are made by trusted lobbies/proxies on the player's behalf via `actor_uuid`; the control plane enforces ownership and plan quotas.

### 3.2 NATS
See `proto/nexus/v1/events.proto` (subjects + KV buckets) — `NexusEvents` constants in Java mirror it.

### 3.3 Pod environment (operator → agent → nexus-core)
| Var | Meaning |
|---|---|
| `NEXUS_SERVER_ID`, `NEXUS_SERVER_KIND`, `NEXUS_GAME_TYPE`, `NEXUS_TEMPLATE`, `NEXUS_REGION`, `NEXUS_FLEET` | identity |
| `NEXUS_DISPLAY_NAME`, `NEXUS_OWNER_UUID`, `NEXUS_MAX_PLAYERS`, `NEXUS_MEMORY_MB` | presentation/limits |
| `NEXUS_SETTINGS` | JSON object of settings (template defaults ⊕ server overrides) |
| `NEXUS_PLUGINS` | comma list of jar names from `/opt/nexus/plugins` to link into `/data/plugins` |
| `NEXUS_CONTROLPLANE_URL`, `NEXUS_TOKEN`, `NEXUS_NATS_URL` | platform access (token from Secret) |
| `NEXUS_PERSISTENCE_MODE`, `NEXUS_SNAPSHOT_PREFIX`, `NEXUS_BACKUP_INTERVAL_SECONDS`, `NEXUS_RETAIN_SNAPSHOTS` | persistence |
| `NEXUS_S3_ENDPOINT`, `NEXUS_S3_BUCKET`, `NEXUS_S3_REGION`, `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` | object storage |
| `NEXUS_IDLE_TIMEOUT_SECONDS`, `NEXUS_MAX_LIFETIME_SECONDS` | lifecycle |
| `NEXUS_VELOCITY_SECRET` | modern-forwarding secret written into `config/paper-global.yml` |
| `NEXUS_TEMPLATE_FILES` | JSON array of `TemplateFile` to fetch before boot |
| `NEXUS_AGENT_URL` | (plugin side) default `http://127.0.0.1:9100` |

Without `NEXUS_SERVER_ID` nexus-core runs **standalone** (local `runServer`): identity from `-Dnexus.*` system properties / defaults, status calls are no-ops.

### 3.4 Image layout (`deploy/docker/paper-runtime`)
`/opt/nexus/paper.jar` (Paper 26.3), `/opt/nexus/plugins/*.jar` (all first-party plugins), `/usr/local/bin/nexus-agent`,
working dir `/data`. Entrypoint: `nexus-agent run -- java <flags> -jar /opt/nexus/paper.jar --nogui`.
One image for every server type keeps node image caches warm (cheap + fast boots). Velocity has its own image.

### 3.5 S3 layout
`servers/<id>/snapshots/<RFC3339>.tar.zst`, `servers/<id>/latest.json` (`{key,size,sha256,created_at}`),
`maps/<game>/<map>.tar.zst`, `templates/<template>/...`.

### 3.6 Labels / annotations / CRDs
The operator is the **only writer of `.status`**. The agent reports via annotations on its own MinecraftServer
(`last-activity`, `agent-state`, `game-state`, `players`, `last-snapshot`, `shutdown-requested`); the operator/control
plane request draining via `drain-requested`. Agents' ServiceAccount may only get/watch/patch MinecraftServers in their namespace.

Group `nexus.jcedeno.us/v1alpha1`: `MinecraftServer` (mcs), `ServerTemplate` (mct), `ServerFleet` (mcf), `NodePool` (np, cluster-scoped).
Constants in `services/api/v1alpha1/groupversion_info.go`. Generated CRDs in `deploy/helm/nexus/crds/`.

### 3.7 Storage
Postgres (control plane) via `pgx` + `goose` migrations in `services/migrations`. Tables: `servers`, `server_members`,
`hostnames`, `templates` (synced from CRDs), `players`, `plans`, `parties`, `party_members`, `match_results`, `player_stats`.

## 4. Java plugin conventions
- Paper plugins use `paper-plugin.yml`; every non-core plugin depends on `NexusCore` (`load: BEFORE`, `join-classpath: true`).
- Commands: Paper Brigadier API (`LifecycleEvents.COMMANDS`). Text: Adventure + MiniMessage, translatable via `Messages`.
- GUIs: `NexusApi.get().menus()`; forms/inputs via Paper Dialogs.
- Never block the main thread; all platform calls return `CompletableFuture` — hop back with the Bukkit scheduler.
- Game logic that does not need Bukkit lives in plain classes with unit tests (JUnit 6 + AssertJ; MockBukkit where needed).

## 5. Cost model (why it is cheap)
- Hibernation to S3 (R2/B2: ~$0.005–0.015/GB-month) instead of always-on worlds.
- Single runtime image, small JVM heaps per template, ZGC/G1 flags from Paper, bin-packing on owned hardware.
- Cloud VMs only on burst, scale to zero, cheapest pool first; Postgres + NATS are tiny.
