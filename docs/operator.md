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
| `--nats-secret-key` | `NEXUS_NATS_SECRET_KEY` | `NEXUS_NATS_URL` |
| `--s3-endpoint` | `NEXUS_S3_ENDPOINT` | Empty, for the SDK endpoint |
| `--s3-bucket` | `NEXUS_S3_BUCKET` | Empty |
| `--s3-region` | `NEXUS_S3_REGION` | `us-east-1` |

The runtime Secret uses the keys `NEXUS_TOKEN`, `NEXUS_VELOCITY_SECRET`, `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY`. Snapshot pods require all four. Ephemeral pods can omit the AWS keys when their templates use no private S3 objects. Each pod receives secret-key references. A credentialed NATS URL can be supplied through a separate Secret. The operator can also reuse the NATS secretKeyRef from its Helm pod. Referenced Secrets must exist in each game namespace. Use `--help` for Zap logging options and kubeconfig flags.

## Pods and template changes

Template settings, placement and resources provide defaults. Server settings override individual keys. Explicit memory limits determine the JVM budget. With no explicit memory limit, the operator uses `memoryMB` MiB, defaulting to 1024. The default memory request equals the limit, and the heap is approximately 80% of that limit. The runtime image supplies the agent entrypoint.

The pod runs as UID/GID 1000 with a read-only root filesystem and writable volumes at `/data` and `/tmp`. ConfigMap template files are projected read-only at `/etc/nexus/templates/<name>/<key>`. The agent ServiceAccount has get, watch and patch on its individual MinecraftServer. Its watch selects `metadata.name=<server-id>`. Kubernetes RBAC scopes patch permission to the object. The agent's annotation-only update behavior is an application contract.

Dedicated nodes receive a preferred affinity weight of 100. All game pods tolerate the burst taint. Placement can constrain the named NodePool, region and additional node labels. Lobbies prefer separate hostnames. The default priority classes are `nexus-lobby` for Lobby and Limbo, `nexus-minigame` for Minigame and CustomGame, and `nexus-persistent` for Persistent. Templates can select `nexus-free`.

Template edits take effect on a subsequent boot. A server runtime edit or a change to the admitted pod spec can trigger replacement. The operator compares spec hashes while ignoring scheduler assignment, scheduling gates and ephemeral debug containers. Snapshot replacement needs a reported zero player count and a fresh snapshot. Ephemeral replacement may proceed while occupied.

## Lifecycle and recovery

| Phase | Observation or action |
|---|---|
| Pending | Resolve the template, create the per-server identity and pod, and wait for scheduling. The Scheduled condition carries scheduler diagnostics. |
| Restoring / Starting | Follow the agent restore annotation and JVM startup. Readiness comes from the agent's HTTP probe on port 9101. |
| Ready | Publish pod address, node, player count, game state, activity and ready time. Schedule the next applicable lifecycle deadline. |
| Draining | Set the drain annotation and allow five seconds for the agent and routers to observe it. Recheck occupancy during automatic idle shutdown and fleet scale-down. |
| Hibernating / Stopping | Delete the exact pod using UID and resource-version preconditions. Snapshot pods get 600 seconds to shut down and upload. Ephemeral pods get 30 seconds. |
| Hibernated | The pod is gone and the agent has recorded a fresh snapshot. Setting desired state to Running creates another pod with the same snapshot prefix. |
| Terminated | Game shutdown, successful pod completion, or an explicit termination ends the run. Fleet-owned terminal CRs are retained for one minute. |
| Failed | Report template errors, pod failures or a missing snapshot acknowledgement. Crashed pods retry after 5 seconds, doubling up to 5 minutes. Three consecutive failures are reported as repeated failures. Five minutes of readiness clears the retry history. |

Persistent and CustomGame idle deadlines run from the most recent activity or the current run's first readiness, whichever is later. A positive player count suppresses idle shutdown. A configured maximum lifetime applies even with connected players. The operator persists the automatic desired-state change so idle servers stay asleep until a wake request. Stopping a snapshot server through desired state keeps its CR and agent permissions available throughout shutdown.

The shutdown handoff records the pre-deletion snapshot key on the CR. If the pod vanishes with only an old backup, the server stays Failed and offline. Check agent logs and the server prefix's `latest.json` before recovering the world. A delayed fresh snapshot annotation resumes reconciliation. The operator relies on this annotation and does not independently query object storage.

## Fleets

Set `nexus.jcedeno.us/demand` to a nonnegative decimal integer. It requests that many additional joinable servers above `spec.buffer` until the control plane lowers or removes it. A ready game counts while WAITING or STARTING with free slots. A ready lobby counts below both its soft capacity and its player limit.

The controller counts starting members toward future capacity and limits creates to available slots under `maxReplicas`. Fleet status reports live replicas, ready and joinable replicas, in-game replicas and players. The Surplus condition records when excess idle capacity first appeared. After the full delay the controller requests termination of empty, joinable members, subject to `minReplicas`. It checks fresh annotations and the resource version before each update and abandons a scale-down when players or an active match appear during drain.

## Contract and verification scope

`v1alpha1.AnnotationFleetDemand` is the only shared API addition. The CRD schemas are unchanged. The private retirement, crash retry and pod-hash annotations are operator bookkeeping. Validation runs at reconciliation time. The test suite exercises controller decisions and API writes in process. Scheduler placement, kubelet probes, SIGTERM delivery and the S3 upload itself require a cluster integration test.
