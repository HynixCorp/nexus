# Nexus agent

The Paper runtime starts `nexus-agent` as PID 1. The agent prepares `/data`, runs Paper, and reports to the MinecraftServer resource and NATS. The operator controls the desired lifecycle and writes resource status.

## Lifecycle

| Stage | Agent behavior |
| --- | --- |
| Restoring | In Snapshot mode, reads `latest.json` and streams the compressed archive into a staging directory under `/data`. Verifies compressed size and SHA-256 before promoting files. A missing manifest starts a fresh server on first boot. A pod launched with a known previous snapshot fails closed on a missing manifest. A reused initialized volume keeps its local data and commits an offline recovery backup before another JVM starts. |
| Preparing | Fetches template files, installs packaged plugin links, removes stale Nexus jars, and writes Paper config and EULA. Persistent servers preserve local settings except for listener, player limit, and forwarding keys required by the runtime. |
| Starting and ready | Starts the JVM and waits for the first nexus-core heartbeat. Readiness expires after 30 seconds without heartbeats and is withdrawn while draining. |
| Running | Publishes binary protobuf heartbeats to `nexus.server.heartbeat.<id>` and writes the same payload to `nexus_servers` when the control plane has created the KV bucket. Player count and game-state annotation changes are spaced at least five seconds apart. Online activity updates are spaced at least 60 seconds apart. |
| Draining | Watches the pod's MinecraftServer by name and reports the drain request to nexus-core. Sets advertised open slots to zero. A plugin's `RequestShutdown` starts draining immediately and writes the recycle annotation at the end of the requested delay. A managed Snapshot agent remains available until the operator issues its final-save request. |
| Stopping | On a matching operator save request, SIGTERM, SIGINT or an Ephemeral recycle deadline, cancels any periodic backup and sends `save-all flush` followed by `stop` to Paper. Sends SIGTERM and then SIGKILL to the child process group if the console shutdown fails to finish in time. An unexpected or unclean Paper exit returns a nonzero status. |
| Uploading and stopped | After a clean Paper stop, Snapshot mode streams a fresh `.tar.zst` to S3, publishes `latest.json`, patches the snapshot reference, and prunes old snapshots. Ephemeral mode stops after Paper exits. |

Periodic backups use a single lease over the Paper-only loopback listener. NexusCore polls once a second, runs `save-off` and `save-all flush` on the server thread, and fires `SnapshotPrepareEvent`. Handlers have five seconds in total to checkpoint their stores. The agent allows up to 30 seconds from issuing the lease to receiving Paper's preparation acknowledgment.

Paper holds the current server turn while the agent writes a compressed archive into an excluded temporary file on `/data`. Keeping the turn prevents explicit player saves, chunk unloads and gameplay writes during capture. The agent allows 12 seconds for the local copy. Paper independently restores saving in a `finally` block with a 16-second capture watchdog. The agent waits up to three seconds for Paper to acknowledge that saving resumed before uploading and committing the archive. S3 upload runs after play resumes. An attempt has a five-minute total budget. The pod needs space for one additional compressed archive while a backup runs.

A timeout, rejected checkpoint, unavailable NexusCore or missing release acknowledgment abandons the attempt and leaves the previous manifest current. Repeated local capture timeouts can indicate a world has outgrown the online capture budget. The consistency guarantee covers Paper files and participating plugin stores. Plugins with independent background writes must register a checkpoint and keep their store stable through capture. Use offline snapshots for workloads that require those files to be included consistently before they adopt the event.

Snapshots use `<prefix>/snapshots/<RFC3339 timestamp>.tar.zst` and `<prefix>/latest.json`. The manifest retains `key`, `size`, `sha256` and `created_at`. It adds `kind`, the managed pod's `pod_uid` and a `retirement_id` for a requested final save. Periodic and crash-recovery uploads use `kind=periodic`. A requested offline save uses `kind=final`. The same receipt fields are included in the `last-snapshot` annotation alongside the existing SnapshotRef fields. A snapshot produced by a hosting activation also records its `hosting_operation` job ID. Snapshot pruning preserves archives and integrity metadata referenced by pinned restore points. Older manifests remain readable.

An interrupted first restore publishes `kind=restore-unchanged` with the original archive key and digest. If the world has never existed, the agent publishes an empty archive with `uninitialized=true` so initial-only templates run on wake. A retry with initialized local data saves that data. Once S3 contains the final receipt, the operator can complete retirement independently of the agent's notification.

The drain watch consumes `nexus.jcedeno.us/retirement-id`, `drain-requested` and `save-request` in the same annotation namespace. On drain the agent publishes zero joinable slots immediately. Paper receives `drain_requested=true` and echoes `nexus.drainClosed=true` in heartbeat metadata after its admission gate has closed and pending logins have settled. A subsequent heartbeat for the current request must report this flag, zero players and zero open slots before the agent sets `nexus.jcedeno.us/drain-ack` to the retirement ID. Cancellation reopens advertised capacity. Archives omit runtime caches, logs, crash reports, direct plugin jars, Paper's remapped plugin cache, session locks, and filesystem links. The agent clears the forwarding secret field in the archived Paper config and sets it from the pod secret on the next boot.

Archives accept regular files and directories. Extraction rejects traversal, links and special files, with limits of 64 GiB compressed, 128 GiB expanded, and one million entries. Give the pod enough ephemeral storage for the expanded world and any template staging. ZIP templates also use disk for the compressed download.

## Environment

| Variable | Purpose and default |
| --- | --- |
| `NEXUS_SERVER_ID` | Stable ID and MinecraftServer name. Leave unset for local standalone Paper. |
| `NEXUS_SERVER_KIND`, `NEXUS_GAME_TYPE`, `NEXUS_TEMPLATE`, `NEXUS_REGION`, `NEXUS_FLEET` | Instance identity. Kind accepts the CRD or protobuf spelling, for example `CustomGame` or `CUSTOM_GAME`. |
| `NEXUS_DISPLAY_NAME`, `NEXUS_OWNER_UUID`, `NEXUS_MAX_PLAYERS` | Identity and presentation. The display name is the default MOTD and max players defaults to 20. |
| `NEXUS_MEMORY_MB`, `NEXUS_SETTINGS` | Java memory budget in MiB, default 1024, and a JSON object of string values. The default max heap is the budget minus a native reserve of max(256 MiB, 25%) (minimum 128 MiB) with G1, leaving room for metaspace, code cache, threads and the agent; templates below about 896 MiB leave little headroom. Set `{"gc":"zgc"}` for ZGC or supply an explicit collector in JVM options. Set `motd` to override the default MOTD. |
| `NEXUS_PLUGINS` | Comma-separated jar basenames from `/opt/nexus/plugins`. Include `nexus-core.jar` for a managed instance. |
| `NEXUS_TEMPLATE_FILES` | JSON array of `{source,path,initialOnly}` objects. See template source paths below. Defaults to empty. |
| `NEXUS_VELOCITY_SECRET` | Shared modern forwarding secret. Required for a managed instance. A local instance with no ID or secret uses standalone online mode. |
| `NEXUS_CONTROLPLANE_URL`, `NEXUS_TOKEN`, `NEXUS_NATS_URL` | Platform endpoints and optional bootstrap token. With the relay active, `Identify` returns its loopback URL and an empty token for Lobby and Persistent instances. Unrelayed instances of those kinds get the configured URL and token. A `nexus-server-<id>` broker login uses the reply inbox `_INBOX.nexus-server-<id>.`. |
| `NEXUS_TOKEN_FILE` | File holding the renewable control-plane token, set by the operator with the token mount. Enables the control-plane relay below. |
| `NEXUS_PERSISTENCE_MODE`, `NEXUS_SNAPSHOT_PREFIX` | `Ephemeral` by default, or `Snapshot`. The default object prefix is `servers/<id>`. |
| `NEXUS_BACKUP_INTERVAL_SECONDS`, `NEXUS_RETAIN_SNAPSHOTS` | Periodic backup interval. Managed Snapshot worlds default to 900 seconds. An explicit zero disables backups. Retention defaults to five snapshots including the current manifest target. |
| `NEXUS_S3_BUCKET`, `NEXUS_S3_ENDPOINT`, `NEXUS_S3_REGION` | Snapshot bucket and storage endpoint. A custom endpoint uses path-style requests. Region defaults to `us-east-1`; use the value expected by the provider. |
| `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN` | S3 credentials from the AWS credential chain. The snapshot role needs permission to list the prefix and its object versions, get, put, delete objects and object versions, and abort multipart uploads. |
| `NEXUS_TEMPLATE_AWS_ACCESS_KEY_ID`, `NEXUS_TEMPLATE_AWS_SECRET_ACCESS_KEY` | Read-only keys for S3 template files, removed from the Paper environment. |
| `NEXUS_POD_UID` | Downward API pod UID used in save receipts. |
| `NEXUS_REQUIRE_SNAPSHOT` | Set to `true` on a new Snapshot pod when the operator already knows a save exists. A missing manifest prevents blank-world initialization. |
| `NEXUS_POD_NAMESPACE` / `POD_NAMESPACE` | Optional namespace override. Defaults to the service account namespace in Kubernetes. |
| `NEXUS_POD_IP` / `POD_IP` | Optional advertised Minecraft host. Defaults to the pod IP resolved from its hostname in Kubernetes, or loopback locally. |
| `NEXUS_TERMINATION_GRACE_PERIOD_SECONDS` | Shutdown budget. Defaults to the operator's 600 seconds for Snapshot mode and 30 seconds for Ephemeral mode. Match it to the pod grace period if you override it. |
| `NEXUS_DATA_DIR`, `NEXUS_PLUGIN_DIR`, `NEXUS_TEMPLATE_DIR` | Local directory overrides. Defaults are `/data`, `/opt/nexus/plugins`, and `/etc/nexus/templates`. |

The operator enforces `NEXUS_IDLE_TIMEOUT_SECONDS` and `NEXUS_MAX_LIFETIME_SECONDS`. nexus-core uses `NEXUS_AGENT_URL` when overriding its default loopback URL.

Template sources include `s3://bucket/key`, `https://host/file`, and `configmap://name/key`. The ConfigMap must be mounted as `/etc/nexus/templates/name/key` or under `NEXUS_TEMPLATE_DIR`. A trusted local launch can also supply an absolute mounted file path. A plain file uses `path` as its filename relative to `/data`. A `.tar.zst`, `.tar.gz`, `.tgz`, or `.zip` uses `path` as its extraction directory. On Snapshot servers, `initialOnly` skips files when a snapshot was restored or the current volume was already initialized.

## Endpoints

- `127.0.0.1:9100` serves Connect `AgentLocalService`. `ReportMatchResult` reports directly to the control plane with the renewable workload token. A verified result succeeds after JetStream acknowledges it. Broker or presence synchronization failures return `unavailable` so the plugin's outbox can retry with the same completion time and `result_id`. Short rounds and ineligible templates are acknowledged without publication. The agent keeps no result queue of its own. Upgrade the control plane before rolling updated agents. Old agents can finish publishing to the legacy stream during the rollout. Eligible results begin reaching stats and reward consumers as agents and game plugins adopt the verified path.
- With `NEXUS_TOKEN_FILE` and an upstream URL set, the same listener relays other paths to the control plane. It replaces each request's `Authorization` header with the latest token from the projected file. Paper inherits the loopback URL, and its environment omits `NEXUS_TOKEN` and `NEXUS_TOKEN_FILE` for every server kind. NexusCore, Paper moderation and the lobby's `/link` accept an empty bearer token at the loopback relay. The agent and Paper share a UID and a mount namespace, so Paper can still read the projected file directly. An unreachable control plane yields `502`.
- A per-server broker login is authorized on each connection. An established grant lasts 24 to 30 hours and the broker can revoke it sooner. The agent keeps retrying when a connection fails. A pod replacement picks up a rotated broker URL.
- `:9101/healthz` responds during restore, startup, and shutdown. `:9101/readyz` tracks Paper heartbeat readiness.
- `:9101/metrics` exports `nexus_agent_tps`, `nexus_agent_mspt`, `nexus_agent_players`, and snapshot duration and byte counts labeled by operation.

## Operations and tests

Build the binary with Go 1.27 and run these from the repository root.

```sh
(cd services && go build -o /tmp/nexus-agent ./cmd/agent)
(cd services && go test -race ./cmd/agent ./internal/agent/...)
(cd services && go vet ./cmd/agent ./internal/agent/...)
/tmp/nexus-agent version
```

Use a stopped data directory for manual snapshot or restore. Both commands take the same directory lock as the running agent.

```sh
nexus-agent snapshot
nexus-agent restore --key 'servers/example/snapshots/2026-12-01T12:00:00Z.tar.zst'
nexus-agent restore --key "$snapshot_key" --sha256 "$snapshot_sha256"
```

`snapshot` uploads the data directory, advances the manifest, and prints the snapshot reference. `restore` uses the manifest checksum for the referenced latest object. Supply `--sha256` to check a historical object against a recorded digest. Without that digest a historical restore verifies the archive format and compression checksum. Restore overlays files and keeps files unique to the destination, so use a fresh directory for an exact rollback.

For runtime builds see [Paper runtime](../deploy/docker/paper-runtime/README.md) and [Velocity](../deploy/docker/velocity/README.md).
