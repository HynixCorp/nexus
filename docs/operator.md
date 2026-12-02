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
| | `NEXUS_NATS_PER_SERVER` | `false`. Mount each server's own `nexus-nats-server-<serverID>` Secret instead of a role Secret |
| | `NEXUS_SOURCE_URL` | Source offer URL passed to Paper. Helm sets it from `global.sourceUrl`. |
| | `NEXUS_MODERATION_OFFICIAL_SERVERS` | `true`. Enable Paper moderation on network-operated lobbies, Minigame fleets and official realms |
| `--credential-wait` | `NEXUS_CREDENTIAL_WAIT` | `60s` |
| `--snapshot-writer-secret` | `NEXUS_SNAPSHOT_WRITER_SECRET` | `nexus-snapshot-{serverID}` |
| `--template-reader-secret` | `NEXUS_TEMPLATE_READER_SECRET` | `nexus-template-reader` |
| `--s3-endpoint` | `NEXUS_S3_ENDPOINT` | Empty, for the SDK endpoint |
| `--s3-bucket` | `NEXUS_S3_BUCKET` | Empty |
| `--s3-region` | `NEXUS_S3_REGION` | `us-east-1` |

The runtime Secret supplies the forwarding key `NEXUS_VELOCITY_SECRET`. Each workload receives individual secret-key references. The game-pod NATS Secret supplies the broker URL. Set the lobby NATS Secret to give Lobby pods their own broker role. Both use `--nats-secret-key`. The chart sets matching operator and control-plane settings from `nats.perServer.enabled` and `auth.moderation.officialServers`. A legacy `NEXUS_PAPER_MODERATION` environment variable still supplies the official setting when the new variable is absent.

### Credential issuance

| Consumer | Secret and keys | Required authority |
|---|---|---|
| Lobby | `nexus-token-<serverID>`, key `NEXUS_TOKEN` | Role `lobby` for the current server identity |
| Persistent | `nexus-token-<serverID>`, key `NEXUS_TOKEN` | Role `server` scoped to that world |
| Minigame and CustomGame with Paper moderation | `nexus-token-<serverID>`, key `NEXUS_TOKEN` | Role `server` scoped to that server, for the two enforcement RPCs |
| Every pod with per-server broker credentials | `nexus-nats-server-<serverID>`, key `NEXUS_NATS_URL` | Broker login for that server's subjects only |
| Snapshot agent | `nexus-snapshot-<serverID>`, keys `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY` | Get, list, upload, prune object versions and abort uploads within this world's prefix |
| Agent fetching any S3 template file | Template-reader Secret, same two AWS key names | GetObject on the designated template and map objects |
| Operator | AWS SDK credential chain in the operator process | GetObject on each world's `latest.json` |

The control plane observes MinecraftServer creation, including fleet members, and issues runtime credentials in the game namespace. Provision storage policies at the object store. Giving each Secret a unique name provides isolation only when the contained credentials have the corresponding prefix restriction. The snapshot-writer Secret setting expands `{serverID}`. Template and snapshot operations use independent credentials even when the same pod needs both.

At boot the operator checks issued keys with an uncached Secret GET and retries every three seconds. `CredentialsReady=False` identifies the missing Secret. After the configured wait, a missing control-plane token emits a `ControlTokenMissing` Warning and the pod starts without the `NEXUS_TOKEN` variable. A missing snapshot writer emits `SnapshotCredentialsMissing` and keeps the world Pending until issuance succeeds. A missing or foreign-owned per-server broker Secret emits `BrokerCredentialsMissing` and also keeps the pod Pending, because a pod without its broker login cannot report. Limbo receives no control-plane token, and Minigame and CustomGame receive one only with Paper moderation.

A pod that receives a token also mounts the token Secret read-only at `/var/run/nexus/token` and gets `NEXUS_TOKEN_FILE`. The mount is optional and follows the Secret, so a token that arrives or is renewed after the pod started reaches it without a restart. The agent re-reads that file and uses the newest token to sign the control-plane requests it relays for Paper on `127.0.0.1:9100`; `NEXUS_TOKEN` is removed from Paper's environment and from the Identify reply. The file is still readable by Paper because both run as the same UID in one container (see docs/agent.md). Moderation-enabled pods also get `NEXUS_MODERATION_ENABLED=true`. Templates and servers cannot set `NEXUS_TOKEN`, `NEXUS_TOKEN_FILE` or `NEXUS_MODERATION_ENABLED` through `env`.

## Pods and template changes

Template settings, placement and resources provide defaults. Server settings override individual keys. Explicit memory limits determine the JVM budget. With no explicit memory limit, the operator uses `memoryMB` MiB, defaulting to 1024. The default memory request equals the limit, and the heap is the limit minus a native reserve of max(256 MiB, 25%) (`HeapMB`, minimum 128 MiB). The runtime image supplies the agent entrypoint.

The pod runs as UID/GID 1000 with a read-only root filesystem and writable volumes at `/data` and `/tmp`. ConfigMap template files are projected read-only at `/etc/nexus/templates/<name>/<key>`. The per-server Role permits `get`, `watch` and `patch` on one named MinecraftServer. The agent selects its own name on watches. Kubernetes RBAC grants mutation at resource granularity. The chart's fail-closed ValidatingAdmissionPolicy and binding constrain each `nexus-agent-<id>` identity in the release namespace to report annotations on its own server. The allowlist covers `last-activity`, `agent-state`, `game-state`, `players`, `last-snapshot`, `shutdown-requested` and `drain-ack` under `nexus.jcedeno.us/`. The policy protects spec, status, labels, finalizers, owners and operator annotations. Deployments outside Helm need the same admission policy and binding for each game namespace. This policy uses the v1 ValidatingAdmissionPolicy API.

Dedicated nodes receive a preferred affinity weight of 100. All game pods tolerate the burst taint. Placement can constrain the named NodePool, region and additional node labels. Lobbies prefer separate hostnames. The default priority classes are `nexus-lobby` for Lobby and Limbo, `nexus-minigame` for Minigame and CustomGame, and `nexus-persistent` for Persistent. Templates can select `nexus-free`.

Template edits take effect on a subsequent boot. A server runtime edit or a change to the admitted pod spec can trigger replacement. The operator compares spec hashes while ignoring scheduler assignment, scheduling gates and ephemeral debug containers. The operator defers runtime replacement while players are present or game state is STARTING or IN_GAME. Snapshot replacement also requires an explicit zero-player observation, and every unforced replacement waits for the drain acknowledgement described under [Emptiness-justified retirement](#emptiness-justified-retirement). Set `nexus.jcedeno.us/force-update=true` on the MinecraftServer to bypass those occupancy and game-state checks. Remove it after the rollout. Every Snapshot replacement of a started pod still requires a verified save. A pod that never reached a node is replaced as described under [Never-started pods](#never-started-pods).

## Lifecycle and recovery

| Phase | Observation or action |
|---|---|
| Pending | Resolve the template, create the per-server identity and pod, and wait for scheduling. The Scheduled condition carries scheduler diagnostics. |
| Restoring / Starting | Follow the agent restore annotation and JVM startup. Readiness comes from the agent's HTTP probe on port 9101. |
| Ready | Publish pod address, node, player count, game state, activity and ready time. Schedule the next applicable lifecycle deadline. |
| Draining | Set the drain flag and a new retirement ID. A retirement justified by emptiness waits for Paper to close admission and report an empty server for this request. New players or an active match cancel it. |
| Hibernating / Stopping | Request a final save for Snapshot pods. Verify its manifest, then delete the exact pod with UID and resource-version preconditions. The pod grace periods remain 600 seconds for Snapshot and 30 seconds for Ephemeral. |
| Hibernated | The pod is gone. Either its committed manifest identifies the retiring pod and request, or the pod was proven never to have started. Setting desired state to Running creates another pod with the same snapshot prefix. |
| Terminated | Ephemeral game shutdown, successful pod completion, or an explicit termination ends the run. Fleet-owned terminal CRs are retained for one minute. |
| Failed | Report template errors, pod failures or a missing final receipt after pod loss. The operator retains failed Snapshot pods. Failed Ephemeral pods retry after 5 seconds, doubling up to 5 minutes. Three consecutive failures are reported as repeated failures. Five minutes of readiness clears the retry history. |

`RetirementConfirmed` is True in Hibernated and Terminated once the pod is gone. See [Retirement confirmation](#retirement-confirmation).

Persistent and CustomGame idle deadlines run from the most recent activity or the current run's first readiness, whichever is later. A positive player count suppresses idle shutdown. A configured maximum lifetime applies even with connected players. The operator persists the automatic desired-state change so idle servers stay asleep until a wake request. Stopping a snapshot server through desired state keeps its CR and agent permissions available throughout shutdown.

### Snapshot retirement and recovery

1. The operator records the actual pod UID, bucket and prefix from the running pod. It sets `nexus.jcedeno.us/retirement-id` to a UUID and `nexus.jcedeno.us/drain-requested=true`.
2. After the drain interval the operator sets `nexus.jcedeno.us/save-request` to the same UUID. This commits the retirement decision. The agent stops Paper and uploads while the pod still owns its emptyDir. A failed upload can retry on the same volume.
3. The operator reads the pinned prefix's `latest.json` while waiting. It checks the archive reference, `pod_uid`, `retirement_id` and a `kind` of `final` or `restore-unchanged`. A periodic upload, including one completed during the drain, cannot authorize deletion.
4. After pod removal the operator checks the manifest again and records its reference in status. If the pod disappeared early, a missing or mismatched receipt leaves the server Failed and the operator keeps retrying. A valid manifest recovers the state even when the agent lost its annotation patch. A wake that races retirement waits for this step.

#### Storage outages

A manifest read that fails, or that returns a receipt for another pod or request, never authorizes deletion. The pod and its emptyDir stay, the phase stays Hibernating with the read error in `status.message`, and `RetirementConfirmed` stays False. The operator retries after 5 seconds and doubles the delay up to one minute. With the pod already gone it starts at 15 seconds. The delay is computed from the drain deadline in the retirement record, so a new leader continues the same schedule. An agent annotation update still triggers an immediate check.

#### Emptiness-justified retirement

Some retirements are allowed only because the server is empty: fleet scale-down, the idle deadline, a maximum lifetime with `nexus.jcedeno.us/lifetime-wait-for-empty=true`, and a runtime replacement without `force-update`. Each of them waits until the agent writes `nexus.jcedeno.us/drain-ack=<retirement-id>` together with a zero player count. The agent writes that acknowledgement after Paper has closed admission for this request, so a player admitted after the last heartbeat keeps the pod. A positive player count or an active match cancels the retirement and reopens admission.

An owner stop, an explicit termination, a hard maximum lifetime and a forced update do not depend on emptiness. They proceed to the save request after the five-second drain interval.

#### Recycle requests

A game or agent asks for a recycle with `nexus.jcedeno.us/shutdown-requested=true` or by letting the pod complete. An Ephemeral server becomes Terminated. A Snapshot server becomes Hibernated instead, through the same verified save, so its owner can start it again. Set `nexus.jcedeno.us/restart-on-recycle=true` on a Snapshot server to keep desired state Running: the operator then retires the pod with a verified save and boots a replacement from that snapshot.

#### Never-started pods

A Snapshot pod that never reached a node has no agent to answer a save request and no volume that could hold world changes. Waiting for its receipt would keep it forever. The operator treats a pod as never started only when all of the following hold:

- `spec.nodeName` is empty. The binding is immutable once set, and a container cannot run without it.
- The pod has no start time, pod IP, host IP or container status, its phase is empty or Pending, and neither `PodScheduled` nor `Ready` is True.
- The MinecraftServer carries no `nexus.jcedeno.us/agent-state` annotation.

Such a pod is retired without a receipt and without reading the object store:

1. The operator adds the finalizer `nexus.jcedeno.us/unscheduled-retirement` to the pod under an optimistic lock.
2. It deletes the pod with UID and resource-version preconditions. A scheduler binding between the read and the delete changes the resource version, so the delete fails and the pod continues on the receipt path. The API server refuses to bind a deleting pod, so a successful delete makes the unbound state permanent.
3. While the finalizer still holds the pod object, the operator records `NeverStarted` in the `nexus.jcedeno.us/retirement` record and emits a `NeverStartedPodRetired` Event. A new leader can therefore tell this delete from a pod that ran and then vanished.
4. It removes the finalizer. The pod disappears and the server becomes Hibernated or Terminated.

`status.lastSnapshot` is unchanged, so the previously committed snapshot stays current and the next boot restores it. A world retired before its first boot is Hibernated with no snapshot and boots as a new world. A retirement that was already waiting on a save request when the operator was upgraded takes this path too.

A never-started pod also skips the drain acknowledgement and the explicit zero-player observation, since no agent exists to send them. Correcting the spec of a world that fits on no node therefore replaces its pod without `force-update`. The same applies to a never-started Ephemeral pod, which is deleted with the same preconditions and needs no finalizer.

The operator removes the finalizer whenever it is not in step 2 or 3: when the retirement is cancelled, when the pod was bound after all, and when the MinecraftServer is deleted.

A pod that was bound to a node but never started a container, for example after an image pull failure, is not covered. The API cannot prove that its container never ran, because kubelet status lags the node. Such a pod stays until its agent starts and publishes a `restore-unchanged` receipt, or until someone repairs the cause. `RetirementConfirmed` stays False for it.

### Retirement confirmation

The operator reports confirmed retirement in the MinecraftServer status condition `RetirementConfirmed`. The control plane uses it to decide when a stopped or deleted server stops consuming compute quota.

| Status | Meaning |
|---|---|
| `True` | During this reconcile an uncached read found no pod named after the server, and `status.phase` is Hibernated or Terminated. For a Snapshot server the world is settled: the final receipt was verified and recorded in `status.lastSnapshot`, or the pod was proven never started and `status.lastSnapshot` is unchanged. The reason is the phase. |
| `False` | A pod still exists, including one that is terminating, or the pod is gone and the stop is not settled. The reason is the phase and the message is `status.message`. |
| absent | The operator has not reconciled this server since it gained the condition. Treat it as False. |

Trust the condition only when its `observedGeneration` equals `metadata.generation`. A pod is created only while desired state is Running, and changing desired state changes the generation. In the reconcile that boots a pod, the operator writes False for the new generation before it creates the pod. A True condition at the current generation therefore means that no pod exists and that none will exist until the spec changes.

`status.podName` is empty whenever no pod was observed, whether or not the save was verified. A server that is Failed with an empty `status.podName` during retirement has lost its pod before the receipt could be verified. It consumes no compute, and its retirement is not confirmed.

Snapshot containers use `restartPolicy: OnFailure`. A JVM crash or an upload failure therefore preserves the emptyDir within the pod. On restart the agent snapshots initialized local data before booting Paper. The default periodic interval is 900 seconds for Snapshot worlds. SkyBlock, Prison and Lifesteal use 300 seconds. Periodic backups from the new runtime require a compatible NexusCore and use its [online save barrier](agent.md#lifecycle). Explicit zero disables periodic backup. Explicit zero also disables template idle and lifetime deadlines. Go callers setting a zero directly can set the corresponding `BackupIntervalSecondsSet`, `IdleTimeoutSecondsSet` or `MaxLifetimeSecondsSet` field. JSON and YAML callers use the ordinary numeric field.

An emptyDir survives container restarts within a pod. Node loss, eviction and out-of-band pod or CR deletion can still destroy data since the last successful backup. A failed terminal Snapshot pod is retained for operator intervention. During an upgrade, hibernate existing Snapshot workloads with their compatible agent and verify their offline archives before switching protocols. An old running agent cannot acknowledge a new save request. A legacy retirement whose pod has already vanished requires manual verification of its archive.

## Fleets

A fleet accepts only Ephemeral templates. A Persistent template or a mismatched kind and persistence mode sets `Valid=False`, emits an `InvalidFleet` Warning and prevents member creation or removal. Persistent servers require Snapshot persistence. The other four kinds use Ephemeral persistence.

Set `nexus.jcedeno.us/demand` to a nonnegative decimal integer. It requests that many additional joinable servers above `spec.buffer` until the control plane lowers or removes it. A ready game counts while WAITING or STARTING with free slots. A ready lobby counts below both its soft capacity and its player limit.

The controller counts starting members toward future capacity and limits creates to available slots under `maxReplicas`. Fleet status reports live replicas, ready and joinable replicas, in-game replicas and players. The Surplus condition records when excess idle capacity first appeared. After the full delay the controller requests termination of empty, joinable members, subject to `minReplicas`. It checks fresh annotations and the resource version before each update and abandons a scale-down when players or an active match appear during drain.

The agent acknowledges scale-down by writing `nexus.jcedeno.us/drain-ack=<retirement-id>` together with a zero player observation after Paper has reported closed admissions. The controller checks the current request and occupancy before deleting the pod. A canceled drain clears the request and reopens capacity on the next heartbeat.

## Verification

The controller tests use Kubernetes fake clients, controlled clocks and injected manifest reads. Agent tests restore archive bytes, interrupt retirement, retry failed manifest publication and exercise fresh Paper drain acknowledgements. Policy tests evaluate the chart's CEL expressions for distinct identities. Kubelet behavior, cloud IAM and live admission require deployment testing.
