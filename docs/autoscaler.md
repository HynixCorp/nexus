# Operating the Nexus burst autoscaler

The operator creates game pods. The Kubernetes scheduler first tries the running cluster, using the game's preference for dedicated machines. A labelled pod with `PodScheduled=False` and reason `Unschedulable` triggers the autoscaler. A single elected controller plans across every NodePool so two pools cannot independently spend the same budget.

## Configure a pool

1. In the provider account, create a firewall for **workers**. Deny unsolicited public ingress on IPv4 and IPv6 and allow outbound DNS, HTTPS, the overlay and return traffic. Use an overlay-accessible k3s server URL. The Terraform edge firewall is for public Velocity nodes.
2. For Vultr, select the region, plan and **numeric OS ID** of an apt-based cloud-init image. Create credentials with permission to list, read, create and delete instances and attach the firewall group. For Linode, select the region, type and cloud-init-capable Debian/Ubuntu image slug, enable instance read/write and access to the attached firewall. Linode workers use legacy configuration interfaces. Confirm provider account quotas and plan availability. [Linode metadata and image support](https://techdocs.akamai.com/cloud-computing/docs/overview-of-the-metadata-service)
3. In the autoscaler's namespace, provision one Secret per provider account with keys `apiToken` and `firewallID` (Vultr firewall group UUID or decimal Linode firewall ID). Provision a bootstrap Secret with `token` containing the secure **agent** join token. For Tailscale, add `tailscaleAuthKey` containing a reusable, preauthorized, ephemeral-machine key restricted to the worker tag. Store secret contents in your secret manager. Kubernetes secret references in a cluster-scoped NodePool resolve in `--secret-namespace`.
4. For WireGuard, set `bootstrap.network: wireguard`. Pre-register one peer per concurrent VM on your routed WireGuard gateway. Give each peer a unique private key, overlay IPv4 address and gateway-side allowed IP. In the bootstrap Secret, put each complete wg-quick configuration in a key named `wg.<pool>-<10 lowercase hex digits>`. A key such as `wg.ewr-games-a1b2c3d4e5` reserves that node identity. Include the gateway endpoint, routes to all cluster node addresses and persistent keepalive as appropriate. Set `maxNodes` within the configured number of slots. The controller reserves names from the available slots across restarts. Both overlays must provide bidirectional connectivity between every node and the control plane.
5. Define the pool. Use measured allocatable CPU and memory **after** OS, kubelet and DaemonSet reservations. Use the actual hourly rate for the selected plan. The example price and capacity below are illustrative.

```yaml
apiVersion: nexus.jcedeno.us/v1alpha1
kind: NodePool
metadata:
  name: ewr-games
  annotations:
    nexus.jcedeno.us/allocatable-millicpu: "3500"
spec:
  provider: vultr
  region: ewr
  plan: vhp-4c-8gb-amd
  image: "2284" # Replace with a verified apt-based cloud-init OS ID.
  minNodes: 0
  maxNodes: 2
  nodeMemoryMB: 7000 # MiB
  hourlyCostMilliUSD: 60
  scaleDownAfterSeconds: 600
  credentialsSecretRef: {name: vultr-workers}
  bootstrap:
    network: tailscale
    joinURL: https://100.64.0.10:6443
    k3sVersion: v1.37.2+k3s1
    tokenSecretRef: {name: k3s-worker-bootstrap}
```

Use `provider: linode`, a Linode region such as `us-east`, a Linode type and an image slug for a second pool. Use separate pool names for different regions or plans. Burst pool names are DNS labels up to 44 characters. Price, memory and CPU must be positive. A static pool needs `provider: static` and `maxNodes`; its inventory consists of nodes labelled both `nexus.jcedeno.us/pool=dedicated` and `nexus.jcedeno.us/node-pool=<pool-name>`.

Only cluster administrators should be able to edit NodePools or the bootstrap and provider Secrets. NodePool configuration authorizes VM purchases and determines which hosts receive credentials. Cloud-init sends the join and overlay material through provider user data. Guests store local bootstrap files as root. The bootstrap installs a persistent forwarding filter for the providers' metadata endpoints before starting k3s. Run game pods unprivileged and on pod networking.

## Budget and placement

The planner sorts pending games by memory then CPU, subtracts requests of bound pods from Ready nodes, and packs remaining demand onto booting VMs. Kubernetes request calculations include init containers and overhead. The controller considers the cheapest compatible new pool, breaking price ties by name. Required node affinity and node selectors match pool labels, including region and NodePool name. Hard taints require matching tolerations. Preferred affinity stays with the Kubernetes scheduler.

A successful pass can create a batch of VMs. Minimum capacity consumes budget first. Every reservation, booting VM, Ready node and draining VM counts against its pool maximum and both global ceilings. A reservation written before the provider POST protects against timeouts and process crashes. The next controller adopts an instance by the NodePool UID, pool name and node-name tags. A failed or ambiguous POST holds its reservation until inventory resolves it or the join deadline passes. An unreadable inventory blocks new purchases across all pools.

The simulation covers the operator's CPU/memory game pods. It skips pods that request extended resources, a custom scheduler, host ports, PVCs, resource claims, required pod affinity/anti-affinity or hard topology spread. Plan sizes and prices are operator inputs. Cloud API quotas, taxes, transfer, storage charges, billing increments and provider-side spend by other clients fall outside the hourly ceiling.

## Flags and credentials

| Flag | Default | Purpose |
| --- | --- | --- |
| `--secret-namespace` | `POD_NAMESPACE` or `nexus` | Secrets and leader election Lease |
| `--max-burst-nodes` | `4` | Global VM count, including reservations |
| `--max-hourly-milliusd` | `200` | Estimated global hourly spend in thousandths of USD |
| `--scale-up-cooldown` | `2m` | Delay between batches for a pool |
| `--poll-interval` | `30s` | Inventory, idle timer and retry refresh |
| `--orphan-timeout` | `20m` | Boot deadline and grace for an absent VM with a stale Node |
| `--leader-elect` | `true` | Coordinate via the `nexus-autoscaler` Lease |
| `--dry-run` | `false` | Read inventory, validate bootstrap and log planned actions |
| `--metrics-bind-address` | `:9090` | Prometheus `/metrics` |
| `--health-probe-bind-address` | `:8081` | `/healthz` and `/readyz` |

Zero for either global cap stops new purchases. Existing nodes still follow normal idle drain. Dry-run suppresses workload, pool-status, finalizer, Event and VM writes. An elected dry-run process still renews its Lease. For a concurrent, read-only preview use `--dry-run --leader-elect=false`. Run one live controller with election enabled. Credentials come from Kubernetes Secrets. Local invocations use the current Kubernetes client configuration.

The service account needs cluster-wide pool, pod and node reads, NodePool metadata and status writes, node updates/deletes and `create pods/eviction`. Limit secret reads and election Lease writes to the configured namespace. Grant Events writes in `default` for cluster-scoped NodePool events.

## Node lifecycle and recovery

Cloud-init enrolls the overlay, disables swap, sets sysctls, enables unattended security updates and installs the exact k3s agent version. It registers the overlay IPv4 as the node IP and runs Flannel on that interface. Node labels identify `pool=burst`, the NodePool name, provider region and configured labels. Every worker has `nexus.jcedeno.us/burst=true:NoSchedule` plus its pool taints.

Pool status records the provider ID, creation time, empty-since time, address and lifecycle state. Watch with `kubectl get nodepools -w`, inspect with `kubectl describe nodepool NAME`, and list pool events with `kubectl events -n default --for NodePool/NAME`. Metrics include `nexus_autoscaler_nodes{pool,state}`, `nexus_autoscaler_provision_seconds` and `nexus_autoscaler_estimated_hourly_milliusd{pool}`.

| Observation | Controller action or operator check |
| --- | --- |
| `provisioning` | Budget reserved. Check the pool condition for credential, firewall, capacity or request errors. |
| `joining` | Check provider metadata support, cloud-init output, overlay ACLs, agent token and `journalctl -u k3s-agent` via the operator console. Keep user data and logs containing credentials private. |
| `ready` | Idle time starts when there are no active, non-DaemonSet Nexus pods. A game returning before the drain decision resets the clock. |
| `draining` | The controller cordons, rechecks live pods and requests policy/v1 eviction. It waits for terminating pods, disruption budgets and active games. Inspect `kubectl get pdb -A` and pods on the node. A static mirror pod needs operator removal. |
| `deleting` | The controller checks node UID/resource version, deletes the Node and confirms disappearance before deleting the verified VM. Provider failures retry. |
| Tagged VM never joins | Above the pool floor it is reclaimed after the join deadline. At the floor, diagnose the VM or temporarily lower the floor to replace it. |
| VM absent, Node remains | A direct provider lookup must confirm the missing ID. After a long NotReady interval the controller removes the stale Node object, using UID/resource-version preconditions. |
| Conflicting ownership | The controller stops mutation of that identity and reports the conflict. Verify node labels and provider tags against the pool status. |

To retire a pool, set `minNodes: 0` and `maxNodes: 0`, let games finish and verify both the VM inventory and `.status.nodes` are empty. Then delete the pool and its Secrets. A finalizer retains the pool while it owns capacity. Keep the account, provider, credentials and ownership tags stable through decommissioning. A pool edit or credential rotation that points at a different cloud account breaks inventory continuity.

## Verify locally

Run these commands from `services/`.

```sh
go build ./cmd/autoscaler ./internal/autoscaler/...
go vet ./cmd/autoscaler ./internal/autoscaler/...
go test -count=1 ./cmd/autoscaler ./internal/autoscaler/...
```

Tests exercise both vendor SDKs against HTTP test servers, the planner, both bootstrap templates, persisted reservations, PDB refusal, ownership checks and orphan handling. For a deployment rehearsal, preview with the production limits in dry-run, then use a staging pool with a one-node cap to verify image boot, overlay MTU, eviction and billing.
