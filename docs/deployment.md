# Deploy Nexus to dedicated k3s and cloud burst

Run the k3s control plane, the Nexus control plane, operator and Velocity edge on owned nodes. Add Vultr or Linode game nodes only when demand exceeds schedulable dedicated capacity. Keep the Postgres writer, JetStream quorum and snapshot storage reachable from their consumers during edge or burst outages. [Infrastructure setup](infrastructure.md) · [Chart values](../deploy/helm/nexus/README.md)

## Prepare the cluster and dependencies

1. Bootstrap the dedicated nodes with the Ansible inventory and playbook under `deploy/ansible`. Establish an overlay route from burst VMs to the k3s join endpoint. Restrict API and node traffic to trusted management and overlay networks.
2. Confirm dedicated nodes are labeled `nexus.jcedeno.us/pool=dedicated`. To support region and pool placement, set `topology.kubernetes.io/region` and `nexus.jcedeno.us/node-pool` to the corresponding NodePool's values. Keep dedicated capacity for controllers and proxies before sizing warm fleets.
3. Provision PostgreSQL with TLS and a backup schedule. With CloudNativePG, install its operator first and set `postgres.cnpg.enabled: true`. Use the CNPG writer Service in the Nexus DSN and create the bootstrap Secret described in the chart.
4. Provision NATS with JetStream and persistent storage. Provide distinct role credentials and a URL reachable from their workloads. Set up clustering and backup according to your deployment's recovery objective.
5. Create an S3-compatible bucket for snapshots and templates, then configure the writer issuer and the two read-only identities below. Apply provider retention and replication independently of the game's own snapshot rotation.
6. Arrange a TCP route to Velocity. The default LoadBalancer Service on 25565 uses k3s ServiceLB. The prod overlay places Velocity on dedicated nodes labeled `svccontroller.k3s.cattle.io/enablelb=true` with `externalTrafficPolicy: Local`. Advertise edge addresses with ready proxy endpoints. When using a different load balancer, adapt the proxy node selector. In hostPort mode, select edge nodes explicitly and route to those nodes with a TCP load balancer or DNS. Point both `play.<domain>` and `*.play.<domain>` at healthy edges. Set any DNS proxy provider to DNS-only unless it supports arbitrary Minecraft TCP traffic.

## Provision namespace credentials

Use your secret manager to create the listed Secrets, or import files from a private directory. Example key generation and import:

```sh
kubectl create namespace nexus
umask 077
nexusctl tokens keygen -out /secure/nexus/jwt.pem
openssl rand -hex 32 | tr -d '\n' > /secure/nexus/forwarding
nexusctl tokens mint -key /secure/nexus/jwt.pem -role proxy -id '*' -ttl 168h \
  | tr -d '\n' > /secure/nexus/proxy-token

kubectl -n nexus create secret generic nexus-jwt --from-file=private-key.pem=/secure/nexus/jwt.pem
kubectl -n nexus create secret generic nexus-proxy-token --from-file=NEXUS_TOKEN=/secure/nexus/proxy-token
kubectl -n nexus create secret generic nexus-runtime \
  --from-file=NEXUS_VELOCITY_SECRET=/secure/nexus/forwarding
kubectl -n nexus create secret generic nexus-postgres --from-file=dsn=/secure/nexus/postgres-dsn
for role in controlplane proxy agent lobby; do
  kubectl -n nexus create secret generic "nexus-nats-$role" \
    --from-file="NEXUS_NATS_URL=/secure/nexus/nats-$role-url"
done
```

Use raw values without line endings for DSNs, URLs, passwords and tokens. The PEM file uses its normal line endings. Schedule token rotation before expiry and coordinate restarts. Limit reads of the signing key and Secrets in the namespace. Install a dedicated registry pull credential on nodes if the Paper image is private. [Secret keys and overrides](../deploy/helm/nexus/README.md#required-secrets)

## NATS permissions

Each role Secret contains `NEXUS_NATS_URL` with its own `nats://user:password@host:4222` URL. Production can use `tls://` URLs for a broker configured with TLS. The bundled broker also reads the raw `password` key from each Secret and uses the usernames in the table. Percent-encode reserved characters in URL credentials. The operator forwards the game or Lobby role Secret reference to each pod. The JetStream request and inbox grants are in the chart configuration. [Bundled NATS permissions](../deploy/helm/nexus/templates/_nats.tpl)

| Role | Publish | Subscribe | JetStream KV |
| --- | --- | --- | --- |
| `controlplane` | `nexus.>` | `nexus.>` | Owns bucket, stream and consumer provisioning. Reads servers and players |
| `proxy` | `nexus.player.assign` for staff transfer, `nexus.broadcast`, `nexus.party.*`, `nexus.moderation.staff-chat` | `nexus.player.assign`, `nexus.player.message`, `nexus.broadcast`, `nexus.party.>`, `nexus.server.lifecycle`, `nexus.moderation.>` | Read `nexus_servers` and read/write `nexus_players` |
| `agent` | `nexus.server.heartbeat.*`, `nexus.match.result` | JetStream replies | Put values in `nexus_servers` |
| `lobby` | `nexus.server.heartbeat.*` | Heartbeats, lifecycle and matchmaking assignments | Read servers and players, write server heartbeats. Lobby queues and transfers use the API. Publishing assignment events is denied |

The bundled static backend users share their role across pods. This allows any game credential to write another server's heartbeat or KV key. Per-server NATS authentication is a follow-up. It needs account-signed user JWTs or an auth callout that binds the workload ID to a subject and key, with a dedicated bootstrap or dynamic credential rotation path. Core result events still carry their server ID in the payload. [NATS authorization](https://docs.nats.io/learn/security/authorization) · [Auth callout](https://docs.nats.io/learn/security/auth-callout)

## Object storage identities

- **Backblaze B2**. Set `s3.snapshotIssuer: b2` and `s3.b2.bucketID` to the native ID of `s3.bucket`. Create `nexus-b2-admin` with `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY` for a B2 application key authorized to list, create and delete keys. B2 key administration can grant account-wide data access, so protect this credential and use a dedicated B2 account when possible. The issuer provisions a distinct application key with `listFiles`, `readFiles`, `writeFiles`, and `deleteFiles` for the configured bucket and the exact `servers/<id>/` name prefix. It deletes the key when the MinecraftServer is deleted. [B2 key API](https://www.backblaze.com/apidocs/b2-create-key) · [B2 key capabilities](https://www.backblaze.com/docs/cloud-storage-application-key-capabilities)
- **MinIO**. Set `s3.snapshotIssuer: minio` and use a MinIO endpoint. Put the administrative key pair in `nexus-minio-admin` using the same key names. The issuer manages a distinct user and policy per world, restricted to `servers/<id>/*`. Bundled development MinIO sets this mode and creates the two read-only users with the bucket bootstrap Job. [MinIO administration API](https://github.com/minio/madmin-go)
- **Shared key**. This is an explicit opt-in. Set `s3.snapshotIssuer: shared` and put the writer in `nexus-snapshot-writer` with the same key names. Every Snapshot pod receives the same key and can exercise its full policy. Long-lived R2 API tokens can scope access by bucket. R2 temporary credentials also support prefix and object restrictions, which require session-token delivery and renewal. Nexus currently issues durable per-world credentials for B2 and MinIO. Use one of those issuers for per-world isolation. [R2 S3 tokens](https://developers.cloudflare.com/r2/get-started/s3/) · [R2 temporary credentials](https://developers.cloudflare.com/r2/api/s3/temporary-credentials/)
- **Operator manifest reader**. Provide `nexus-snapshot-reader` (or the operator's AWS workload identity) with read access to `servers/*/latest.json`. On IAM-compatible providers grant `s3:GetObject` for that resource pattern. With B2, grant `readFiles` on the world bucket with prefix `servers/` because B2 uses leading prefixes. The operator uses this credential to confirm a final save before pod removal. Game pods receive only their writer credentials.
- **Template reader**. Create `nexus-template-reader` with the same two AWS keys for any S3-backed template. Grant read-only access to the relevant template and map objects. The operator injects it as `NEXUS_TEMPLATE_AWS_ACCESS_KEY_ID` and `NEXUS_TEMPLATE_AWS_SECRET_ACCESS_KEY` into pods with S3 template files.

By default, external snapshot issuance is disabled. Configure an issuer before creating persistent worlds, or provision each world's writer separately. On an issuer migration, drain running worlds before changing their mounted credentials. Preserve the old admin configuration for any MinecraftServers that still need provider keys revoked. Finalizers block deletion while the configured provider cannot revoke a key. Use the control-plane DeleteServer operation to retire a persistent world gracefully.

## Install and verify

Check out a release, or unpack its chart from the GitHub release assets. Put site values in a private, versioned deployment repository. Example site values:

```yaml
global:
  imageTag: v0.1.0
  playDomain: play.your-domain.example
s3:
  endpoint: https://s3.us-west-004.backblazeb2.com
  bucket: nexus-prod
  region: us-west-004
  snapshotIssuer: b2
  b2:
    bucketID: your-native-b2-bucket-id
```

```sh
kubectl apply --server-side -f deploy/helm/nexus/crds
kubectl wait --for=condition=Established crd \
  minecraftservers.nexus.jcedeno.us servertemplates.nexus.jcedeno.us \
  serverfleets.nexus.jcedeno.us nodepools.nexus.jcedeno.us --timeout=90s
helm upgrade --install nexus deploy/helm/nexus -n nexus --skip-crds \
  -f deploy/helm/nexus/values-prod.yaml -f /secure/nexus/site-values.yaml \
  --wait --timeout 10m
kubectl -n nexus get pods,svc,mct,mcf,mcs
kubectl -n nexus port-forward svc/nexus-controlplane 8080:8080
```

Check `/readyz` and run `nexusctl templates list` and `nexusctl servers list` with a short-lived admin token. Join the base hostname and a warm minigame through Velocity. For a test persistent world, verify first boot, hibernation with a snapshot, and wake through its dedicated hostname. Keep the API internal and access it through port-forwarding or an authenticated management endpoint.

For the dashboard, set `auth.web.origin` to its exact HTTPS origin and create `nexus-web-jwt/private-key.pem` with a separate signing key. Pass Microsoft or Stripe credentials via `controlplane.env` Secret references. Route the dashboard's Connect and Stripe webhook paths to the control-plane Service. [Dashboard setup](web.md)

## Enable burst

Set `autoscaler.enabled: true` and enable one of the example NodePools after adapting provider region, plan, image, real hourly price and maximum nodes. Create the provider credential Secret with keys `apiToken` and `firewallID` and the overlay bootstrap Secret with key `token` for k3s and `tailscaleAuthKey` when using Tailscale. Use a scoped k3s join token and a dedicated overlay identity. Verify Vultr’s numeric OS ID or Linode’s cloud-init image slug and the cloud firewall before enabling a pool. Set `bootstrap.k3sVersion` to the exact compatible k3s agent release and size `nexus.jcedeno.us/allocatable-millicpu` for allocatable CPU after host reservations. Inspect failures with `kubectl events -n default --for NodePool/NAME`. Keep `nexus.jcedeno.us/burst=true:NoSchedule` on burst nodes and the `nexus.jcedeno.us/pool=burst` label.

Start with `--dry-run`, check logs against a known unschedulable game pod, and explicitly set the overall node and hourly limits before enabling provisioning. Check join, labels, taints, image pulls, game scheduling, drain, and provider instance deletion with a single canary node. Monitor both actual provider usage and the dashboard estimate. [Scaling and incident runbooks](operations.md)
