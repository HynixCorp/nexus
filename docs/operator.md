# Nexus operator

The operator runs three controller-runtime controllers. MinecraftServer owns each game pod and agent identity. ServerFleet maintains warm capacity. ServerTemplate validates blueprints and emits a Kubernetes Event for each observed template generation.

## Run and verify

The Helm chart installs the CRDs, PriorityClasses, operator and namespace RBAC. Provision the runtime Secret in the game namespace and configure S3 before starting snapshot servers. For a development operator using the current kubeconfig, install the same CRDs and PriorityClasses and run the following from the repository root.

```sh
cd services
go run ./cmd/operator --namespace=games --leader-election-namespace=games
```

The namespace-scoped RBAC example is in `services/config/rbac/operator.yaml`. Its RoleBinding grants the service account in the namespace where the example is applied. An all-namespace operator needs equivalent permissions across its watch scope and permission to manage its Lease in the election namespace.

```sh
kubectl -n games apply -f services/config/rbac/operator.yaml
kubectl -n games apply -f services/config/samples/lobby.yaml
kubectl -n games get mcf,mcs,pod
kubectl -n games describe mcs <server-id>
```

Run the package checks from `services/`. Tests use the controller-runtime fake client, a controlled clock and pure scheduling and lifecycle decisions.

```sh
go build ./cmd/operator ./internal/operator/...
go vet ./cmd/operator ./internal/operator/...
go test ./cmd/operator ./internal/operator/...
```

## Startup configuration

Command-line flags override environment defaults. The Helm chart supplies its namespace, release-specific service URLs, storage settings and runtime Secret name.

| Flag | Environment default | Fallback |
|---|---|---|
| `--namespace` | `NEXUS_NAMESPACE`, then `WATCH_NAMESPACE` | All namespaces |
| `--leader-elect` | | `true` |
| `--leader-election-namespace` | `POD_NAMESPACE` | Watch namespace, then in-cluster namespace |
| `--max-concurrent-reconciles` | | 4 workers per controller |
| `--metrics-bind-address` | | `:8080` at `/metrics` |
| `--health-probe-bind-address` | | `:8081` at `/healthz` and `/readyz` |
| `--platform-secret` | `NEXUS_RUNTIME_SECRET`, then `NEXUS_PLATFORM_SECRET` | `nexus-runtime` |
| `--data-size-limit` | `NEXUS_DATA_SIZE` | `10Gi` |
| `--controlplane-url` | `NEXUS_CONTROLPLANE_URL` | `http://nexus-controlplane:8080` |
| `--nats-url` | `NEXUS_NATS_URL` | `nats://nexus-nats:4222` |
| `--nats-secret` | `NEXUS_NATS_SECRET` | Use URL configuration |
| `--lobby-nats-secret` | `NEXUS_LOBBY_NATS_SECRET` | Use the game-pod NATS setting |
| `--nats-secret-key` | `NEXUS_NATS_SECRET_KEY` | `NEXUS_NATS_URL` |
| `--credential-wait` | `NEXUS_CREDENTIAL_WAIT` | `60s` |
| `--snapshot-writer-secret` | `NEXUS_SNAPSHOT_WRITER_SECRET` | `nexus-snapshot-{serverID}` |
| `--template-reader-secret` | `NEXUS_TEMPLATE_READER_SECRET` | `nexus-template-reader` |
| `--s3-endpoint` | `NEXUS_S3_ENDPOINT` | Empty, for the SDK endpoint |
| `--s3-bucket` | `NEXUS_S3_BUCKET` | Empty |
| `--s3-region` | `NEXUS_S3_REGION` | `us-east-1` |

The runtime Secret supplies the forwarding key `NEXUS_VELOCITY_SECRET`. Each workload receives individual secret-key references. The game-pod NATS Secret supplies the broker URL. Set the lobby NATS Secret to give Lobby pods their own broker role. Both use `--nats-secret-key`.

### Credential issuance

| Consumer | Secret and keys | Required authority |
|---|---|---|
| Lobby | `nexus-token-<serverID>`, key `NEXUS_TOKEN` | Role `lobby` for the current server identity |
| Persistent | `nexus-token-<serverID>`, key `NEXUS_TOKEN` | Role `server` scoped to that world |
| Snapshot agent | `nexus-snapshot-<serverID>`, keys `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY` | Get, list, upload, prune and abort uploads within this world's prefix |
| Agent fetching any S3 template file | Template-reader Secret, same two AWS key names | GetObject on the designated template and map objects |
| Operator | AWS SDK credential chain in the operator process | GetObject on each world's `latest.json` |

The control plane observes MinecraftServer creation, including fleet members, and issues runtime credentials in the game namespace. Provision storage policies at the object store. Giving each Secret a unique name provides isolation only when the contained credentials have the corresponding prefix restriction. The snapshot-writer Secret setting expands `{serverID}`. Template and snapshot operations use independent credentials even when the same pod needs both.

At boot the operator checks issued keys with an uncached Secret GET and retries every three seconds. `CredentialsReady=False` identifies the missing Secret. After the configured wait, a missing control-plane token emits a `ControlTokenMissing` Warning and the Lobby or Persistent pod starts without that environment variable. A missing snapshot writer emits `SnapshotCredentialsMissing` and keeps the world Pending until issuance succeeds. A token arriving after pod creation becomes available on the next boot. Minigame, CustomGame and Limbo receive no control-plane token.

## Pods and template changes

Template settings, placement and resources provide defaults. Server settings override individual keys. Explicit memory limits determine the JVM budget. With no explicit memory limit, the operator uses `memoryMB` MiB, defaulting to 1024. The default memory request equals the limit, and the heap is approximately 80% of that limit. The runtime image supplies the agent entrypoint.

The pod runs as UID/GID 1000 with a read-only root filesystem and writable volumes at `/data` and `/tmp`. ConfigMap template files are projected read-only at `/etc/nexus/templates/<name>/<key>`. The per-server Role permits `get`, `watch` and `patch` on one named MinecraftServer. The agent selects its own name on watches. Kubernetes RBAC grants mutation at resource granularity. The chart's fail-closed ValidatingAdmissionPolicy and binding constrain each `nexus-agent-<id>` identity in the release namespace to report annotations on its own server. The allowlist covers `last-activity`, `agent-state`, `game-state`, `players`, `last-snapshot`, `shutdown-requested` and `drain-ack` under `nexus.jcedeno.us/`. The policy protects spec, status, labels, finalizers, owners and operator annotations. Deployments outside Helm need the same admission policy and binding for each game namespace. This policy uses the v1 ValidatingAdmissionPolicy API.

Dedicated nodes receive a preferred affinity weight of 100. All game pods tolerate the burst taint. Placement can constrain the named NodePool, region and additional node labels. Lobbies prefer separate hostnames. The default priority classes are `nexus-lobby` for Lobby and Limbo, `nexus-minigame` for Minigame and CustomGame, and `nexus-persistent` for Persistent. Templates can select `nexus-free`.

Template edits take effect on a subsequent boot. A server runtime edit or a change to the admitted pod spec can trigger replacement. The operator compares spec hashes while ignoring scheduler assignment, scheduling gates and ephemeral debug containers. The operator defers runtime replacement while players are present or game state is STARTING or IN_GAME. Snapshot replacement also requires an explicit zero-player observation. Set `nexus.jcedeno.us/force-update=true` on the MinecraftServer to bypass those occupancy and game-state checks. Remove it after the rollout. Every Snapshot replacement still requires a verified save.

## Lifecycle and recovery

| Phase | Observation or action |
|---|---|
| Pending | Resolve the template, create the per-server identity and pod, and wait for scheduling. The Scheduled condition carries scheduler diagnostics. |
| Restoring / Starting | Follow the agent restore annotation and JVM startup. Readiness comes from the agent's HTTP probe on port 9101. |
| Ready | Publish pod address, node, player count, game state, activity and ready time. Schedule the next applicable lifecycle deadline. |
| Draining | Set the drain flag and a new retirement ID. Fleet scale-down waits for Paper to close admission and report an empty server for this request. New players or an active match cancel scale-down. |
| Hibernating / Stopping | Request a final save for Snapshot pods. Verify its manifest, then delete the exact pod with UID and resource-version preconditions. The pod grace periods remain 600 seconds for Snapshot and 30 seconds for Ephemeral. |
| Hibernated | The pod is gone and its committed manifest identifies the retiring pod and request. Setting desired state to Running creates another pod with the same snapshot prefix. |
| Terminated | Game shutdown, successful pod completion, or an explicit termination ends the run. Fleet-owned terminal CRs are retained for one minute. |
| Failed | Report template errors, pod failures or a missing final receipt after pod loss. The operator retains failed Snapshot pods. Failed Ephemeral pods retry after 5 seconds, doubling up to 5 minutes. Three consecutive failures are reported as repeated failures. Five minutes of readiness clears the retry history. |

Persistent and CustomGame idle deadlines run from the most recent activity or the current run's first readiness, whichever is later. A positive player count suppresses idle shutdown. A configured maximum lifetime applies even with connected players. The operator persists the automatic desired-state change so idle servers stay asleep until a wake request. Stopping a snapshot server through desired state keeps its CR and agent permissions available throughout shutdown.

### Snapshot retirement and recovery

1. The operator records the actual pod UID, bucket and prefix from the running pod. It sets `nexus.jcedeno.us/retirement-id` to a UUID and `nexus.jcedeno.us/drain-requested=true`.
2. After the drain interval the operator sets `nexus.jcedeno.us/save-request` to the same UUID. This commits the retirement decision. The agent stops Paper and uploads while the pod still owns its emptyDir. A failed upload can retry on the same volume.
3. The operator reads the pinned prefix's `latest.json` every five seconds while waiting. It checks the archive reference, `pod_uid`, `retirement_id` and a `kind` of `final` or `restore-unchanged`. A periodic upload, including one completed during the drain, cannot authorize deletion.
4. After pod removal the operator checks the manifest again and records its reference in status. If the pod disappeared early, a missing or mismatched receipt leaves the server Failed with a 15-second retry. A valid manifest recovers the state even when the agent lost its annotation patch. A wake that races retirement waits for this step.

Snapshot containers use `restartPolicy: OnFailure`. A JVM crash or an upload failure therefore preserves the emptyDir within the pod. On restart the agent snapshots initialized local data before booting Paper. The default periodic interval is 900 seconds for Snapshot worlds. Explicit zero disables periodic backup. Explicit zero also disables template idle and lifetime deadlines. Go callers setting a zero directly can set the corresponding `BackupIntervalSecondsSet`, `IdleTimeoutSecondsSet` or `MaxLifetimeSecondsSet` field. JSON and YAML callers use the ordinary numeric field.

An emptyDir survives container restarts within a pod. Node loss, eviction and out-of-band pod or CR deletion can still destroy data since the last successful backup. A failed terminal Snapshot pod is retained for operator intervention. During an upgrade, hibernate existing Snapshot workloads with their compatible agent and verify their offline archives before switching protocols. An old running agent cannot acknowledge a new save request. A legacy retirement whose pod has already vanished requires manual verification of its archive.

## Fleets

A fleet accepts only Ephemeral templates. A Persistent template or a mismatched kind and persistence mode sets `Valid=False`, emits an `InvalidFleet` Warning and prevents member creation or removal. Persistent servers require Snapshot persistence. The other four kinds use Ephemeral persistence.

Set `nexus.jcedeno.us/demand` to a nonnegative decimal integer. It requests that many additional joinable servers above `spec.buffer` until the control plane lowers or removes it. A ready game counts while WAITING or STARTING with free slots. A ready lobby counts below both its soft capacity and its player limit.

The controller counts starting members toward future capacity and limits creates to available slots under `maxReplicas`. Fleet status reports live replicas, ready and joinable replicas, in-game replicas and players. The Surplus condition records when excess idle capacity first appeared. After the full delay the controller requests termination of empty, joinable members, subject to `minReplicas`. It checks fresh annotations and the resource version before each update and abandons a scale-down when players or an active match appear during drain.

The agent acknowledges scale-down by writing `nexus.jcedeno.us/drain-ack=<retirement-id>` together with a zero player observation after Paper has reported closed admissions. The controller checks the current request and occupancy before deleting the pod. A canceled drain clears the request and reopens capacity on the next heartbeat.

## Verification

The controller tests use Kubernetes fake clients, controlled clocks and injected manifest reads. Agent tests restore archive bytes, interrupt retirement, retry failed manifest publication and exercise fresh Paper drain acknowledgements. Policy tests evaluate the chart's CEL expressions for distinct identities. Kubelet behavior, cloud IAM and live admission require deployment testing.
