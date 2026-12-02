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
for role in controlplane proxy agent lobby official; do
  kubectl -n nexus create secret generic "nexus-nats-$role" \
    --from-file="NEXUS_NATS_URL=/secure/nexus/nats-$role-url"
done
```

The `agent`, `lobby` and `official` Secrets are unnecessary with [per-server broker credentials](#per-server-broker-credentials). The `official` Secret is required in shared-role mode when official moderation is enabled. With bundled NATS, add the matching raw `password` key to each role Secret.

Use raw values without line endings for DSNs, URLs, passwords and tokens. The PEM file uses its normal line endings. Schedule token rotation before expiry and coordinate restarts. Limit reads of the signing key and Secrets in the namespace. Install a dedicated registry pull credential on nodes if the Paper image is private. [Secret keys and overrides](../deploy/helm/nexus/README.md#required-secrets)

## NATS permissions

Each role Secret contains `NEXUS_NATS_URL` with its own `nats://user:password@host:4222` URL. Production can use `tls://` URLs for a broker configured with TLS. The bundled broker also reads the raw `password` key from each Secret and uses the usernames in the table. Percent-encode reserved characters in URL credentials. The JetStream request and inbox grants are in the chart configuration. [Bundled NATS permissions](../deploy/helm/nexus/templates/_nats.tpl)

| Role | Publish | Subscribe | JetStream KV |
| --- | --- | --- | --- |
| `controlplane` | `nexus.>` | `nexus.>` | Owns bucket, stream and consumer provisioning. Reads servers and players |
| `proxy` | `nexus.player.assign` for staff transfer, `nexus.broadcast`, `nexus.party.*`, `nexus.moderation.staff-chat` | `nexus.player.assign`, `nexus.player.message`, `nexus.player.roles`, `nexus.broadcast`, `nexus.party.>`, `nexus.server.lifecycle`, `nexus.moderation.>` | Read `nexus_servers` and read/write `nexus_players` |
| `agent` | `nexus.server.heartbeat.*`, `nexus.match.result`, `nexus.match.result.*` | JetStream replies, `nexus.player.roles` | Put values in `nexus_servers` |
| `official` | Same as `agent` | Same as `agent`, plus `nexus.moderation.punishment` and `nexus.moderation.report` | Put values in `nexus_servers` |
| `lobby` | `nexus.server.heartbeat.*` | Heartbeats, lifecycle, matchmaking assignments and `nexus.player.roles` | Read servers and players, write server heartbeats. Lobby queues and transfers use the API. Publishing assignment events is denied |

The default uses the role-wide `agent`, `lobby` and `official` users. A role-wide login can publish another server's heartbeat or KV key. Per-server mode gives each workload its own credentials.

With `auth.moderation.officialServers: true` (the default), lobbies also receive punishment and report events. The operator uses the `official` login for moderation-enabled Minigame fleet members, tournament arenas and official realms. Player-owned worlds and custom games use `agent`, whose grants exclude moderation subjects. Staff chat stays with the proxy. Every per-server login may subscribe to `nexus.player.roles` for role permission updates. [Network roles](roles.md)

### Per-server broker credentials

Set `nats.perServer.enabled: true` to give each MinecraftServer its own broker login. The broker hands logins it does not know to the control plane through a NATS auth callout. The control plane checks the login against the server's own Secret and answers with a grant for that server only. [Auth callout](https://docs.nats.io/learn/security/auth-callout) · [Grant construction](../services/internal/controlplane/nats_auth.go)

| Login | Publish | Subscribe |
| --- | --- | --- |
| Every `nexus-server-<id>` | `nexus.server.heartbeat.<id>`, `nexus.match.result.<id>`, `$KV.nexus_servers.<id>` and the bucket's stream info | Replies under `_INBOX.nexus-server-<id>.` only |
| Lobby, additionally | Read-only JetStream requests for the `nexus_servers` watch and `nexus_players` lookups | `nexus.server.heartbeat.*`, `nexus.server.lifecycle`, `nexus.player.assign` |
| Official lobbies, Minigame fleet members, tournament arenas and declared realms with Paper moderation, additionally | | `nexus.moderation.punishment`, `nexus.moderation.report` |

1. Generate the callout keys once and store the seeds only where the control plane can read them. The command refuses an existing directory and prints the two public keys as chart values.

   ```sh
   umask 077
   controlplane nats-keys /secure/nexus/nats-auth
   kubectl -n nexus create secret generic nexus-nats-workload-auth \
     --from-file=account.seed=/secure/nexus/nats-auth/account.seed \
     --from-file=curve.seed=/secure/nexus/nats-auth/curve.seed
   ```

2. Set `nats.perServer.enabled`, `nats.perServer.issuer` and `nats.perServer.xkey` from the printed values. Only the `controlplane` and `proxy` role Secrets are needed in this mode.
3. With an external broker, set `nats.perServer.workloadURL` to the credential-free URL game pods use and `nats.perServer.account` to the account they join. Configure the callout with the same `issuer` and `xkey`. Exempt the control-plane, proxy and system users from the callout. The control-plane user needs subscribe access to `$SYS.REQ.USER.AUTH` and publish access to `$SYS._INBOX.>`. Add an authenticated system-account URL under the `system.url` key in the existing `nats.perServer.signingSecret`. That user needs publish access to `$SYS.REQ.SERVER.PING.CONNZ`, `$SYS.REQ.SERVER.*.CONNZ`, and `$SYS.REQ.SERVER.*.KICK` and subscribe access to `_INBOX.>`. The bundled broker configures this user using the existing control-plane broker Secret.

The control plane writes `nats://nexus-server-<id>:<password>@<broker>` to the owned Secret `nexus-nats-server-<id>`. The operator mounts it as `NEXUS_NATS_URL` and keeps the pod Pending until it exists. Agent and Paper use the per-server reply inbox automatically. A game result is published on the server's own subject, and the control plane discards a result whose payload names another server.

Established grants last 24 to 30 hours. The leader actively disconnects grants for deleted, dormant or rotated credentials through the system account. Each new connection needs a callout response within `nats.perServer.timeoutSeconds` (default four seconds). The chart runs at least two control-plane replicas with per-server mode enabled. Each replica answers logins from its cache, independently of the worker lease. Use PostgreSQL for the shared metadata.

With `networkPolicy.enabled`, the bundled broker admits the release's control plane, proxy and game pods on TCP 4222. The configured monitoring pods can reach TCP 8222. External brokers need equivalent ingress restrictions. Preserve the clients' source IPs where possible so each pod receives its own callout rate limit.

### Workload tokens

The control plane issues `nexus-token-<id>` to lobbies, Minigame and CustomGame workloads, player-owned Persistent worlds, and declared official realms. `auth.gameServerReads` defaults to true and enables economy, role and progression reads for connected players on game workloads. Paper moderation is a separate policy. It enables report submission and mute enforcement for official workloads. `auth.moderation.playerServers` must be false. A legacy `auth.paperModeration` boolean still overrides the official setting when supplied. Remove it to adopt the new default. The control plane verifies workload ownership even when official moderation is enabled. [Moderation credentials](moderation.md#credentials) · [Economy scope](economy.md)

- A token lasts `auth.workloadTokenTTL` (`NEXUS_WORKLOAD_TOKEN_TTL`, default `24h`, minimum `10m`). The control plane writes a renewed token to the Secret once half of that has elapsed.
- The operator projects the Secret as a file. The agent relays Paper's control-plane requests on `127.0.0.1:9100` and signs each one with the newest token, so a running pod picks up a renewal within the kubelet's Secret sync period. No restart is needed.
- Paper receives neither the token value nor the token path in its environment while the relay is active. The agent and JVM run as the same UID in the same container, so Paper can read the projected file directly if it knows the path.
- Each token names a revocation generation recorded on the MinecraftServer as `nexus.jcedeno.us/token-generation`. Deleting or replacing the token Secret makes the control plane issue the next generation, which rejects every earlier token immediately. Hibernation retires the token the last pod started with, and tokens are refused while a server is Hibernated or Terminated.
- To revoke one server's token by hand, delete its `nexus-token-<id>` Secret. The control plane reissues it within a minute.

## Object storage identities

- **Backblaze B2**. Set `s3.snapshotIssuer: b2` and `s3.b2.bucketID` to the native ID of `s3.bucket`. Create `nexus-b2-admin` with `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY` for a B2 application key authorized to list, create and delete keys. B2 key administration can grant account-wide data access, so protect this credential and use a dedicated B2 account when possible. The issuer provisions a distinct application key with `listFiles`, `readFiles`, `writeFiles`, and `deleteFiles` for the configured bucket and the exact `servers/<id>/` name prefix. It records the issued key ID and bucket ID on the MinecraftServer as `nexus.jcedeno.us/snapshot-key-id` and `nexus.jcedeno.us/snapshot-storage`, and deletes that key when the MinecraftServer is deleted, whatever bucket is configured by then. [B2 key API](https://www.backblaze.com/apidocs/b2-create-key) · [B2 key capabilities](https://www.backblaze.com/docs/cloud-storage-application-key-capabilities)
- **MinIO**. Set `s3.snapshotIssuer: minio` and use a MinIO endpoint. Put the administrative key pair in `nexus-minio-admin` using the same key names. The issuer manages a distinct user and policy per world. The policy allows `s3:ListBucket` and `s3:ListBucketVersions` on the bucket for the prefix `servers/<id>/*`, and `s3:GetObject`, `s3:PutObject`, `s3:DeleteObject`, `s3:DeleteObjectVersion`, `s3:AbortMultipartUpload` and `s3:ListMultipartUploadParts` on objects under it. Policies issued by an earlier release are replaced in place on the next credential scan. Bundled development MinIO sets this mode and creates the two read-only users with the bucket bootstrap Job. [MinIO administration API](https://github.com/minio/madmin-go)
- **Shared key**. This is an explicit opt-in. Set `s3.snapshotIssuer: shared` and put the writer in `nexus-snapshot-writer` with the same key names. Every Snapshot pod receives the same key and can exercise its full policy. Long-lived R2 API tokens can scope access by bucket. R2 temporary credentials also support prefix and object restrictions, which require session-token delivery and renewal. Nexus currently issues durable per-world credentials for B2 and MinIO. Use one of those issuers for per-world isolation. [R2 S3 tokens](https://developers.cloudflare.com/r2/get-started/s3/) · [R2 temporary credentials](https://developers.cloudflare.com/r2/api/s3/temporary-credentials/)
- **Operator manifest reader**. Provide `nexus-snapshot-reader` (or the operator's AWS workload identity) with read access to `servers/*/latest.json`. On IAM-compatible providers grant `s3:GetObject` for that resource pattern. With B2, grant `readFiles` on the world bucket with prefix `servers/` because B2 uses leading prefixes. The operator uses this credential to confirm a final save before pod removal. Game pods receive only their writer credentials.
- **Snapshot cleanup**. After a world is deleted and its retirement is confirmed, the control plane removes every object version beneath `servers/<id>/`. With the MinIO issuer it uses the MinIO administrator. For any other store set `s3.snapshotCleanupSecret` to a Secret holding `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY` for an identity that can list and delete object versions under `servers/`, or give the control plane an ambient AWS identity with that access. With B2, use an application key with `listFiles` and `deleteFiles` on the world bucket. The chart passes `s3.region` to the control plane as `NEXUS_S3_REGION` for these requests. Without a usable identity, deleted worlds stay queued for cleanup.
- **Template reader**. Create `nexus-template-reader` with the same two AWS keys for any S3-backed template. Grant read-only access to the relevant template and map objects. The operator injects it as `NEXUS_TEMPLATE_AWS_ACCESS_KEY_ID` and `NEXUS_TEMPLATE_AWS_SECRET_ACCESS_KEY` into pods with S3 template files.

By default, external snapshot issuance is disabled. Configure an issuer before creating persistent worlds, or provision each world's writer separately. After a bucket change under the same issuer, each world keeps its original writer while its pod runs. Once the pod is gone the control plane revokes the recorded key and issues one for the new bucket. Moving the stored archives is a separate task. To switch between issuers, drain running worlds before changing their mounted credentials and preserve the old admin configuration for any MinecraftServers that still need provider keys revoked. Finalizers block deletion while the configured provider cannot revoke a key. Use the control-plane DeleteServer operation to retire a persistent world gracefully.

## Install and verify

Check out a release, or unpack its chart from the GitHub release assets. Put site values in a private, versioned deployment repository. Example site values:

```yaml
global:
  imageTag: v0.1.0
  playDomain: play.your-domain.example
controlplane:
  # Regions players may request and the lowest plan allowed in each.
  regionPlans: {ewr: free, fra: plus}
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

`controlplane.regionPlans` is the placement catalog, rendered as `NEXUS_REGION_PLANS`. A player can request only a listed region, and only on a plan at or above the one named. An empty plan opens the region to every plan. With the default empty catalog players cannot pick a region and servers use their template's placement.

Before an install or upgrade, check the rendered chart against the installed CRDs. Helm applies server-side, and the API server rejects a template, fleet or pool value that names a field its CRD does not declare. The dry run reports the same error without changing the cluster.

```sh
helm template nexus deploy/helm/nexus -n nexus --skip-crds \
  -f deploy/helm/nexus/values-prod.yaml -f /secure/nexus/site-values.yaml \
  | kubectl apply --server-side --dry-run=server -f -
```

Without a cluster, `go test ./internal/controlplane -run '^TestChart'` from `services/` renders the chart with Helm and checks its custom resources against the CRD types and its broker configuration against an embedded NATS server.

On a cold install the control plane starts before its broker is reachable. It answers `/healthz`, reports `503` on `/readyz` with the dependency it is waiting for, and retries the NATS connection with a delay that doubles up to 15 seconds. The pod stays unready, without restarting, until JetStream answers.

Check `/readyz` and run `nexusctl templates list` and `nexusctl servers list` with a short-lived admin token. Join the base hostname and a warm minigame through Velocity. For a test persistent world, verify first boot, hibernation with a snapshot, and wake through its dedicated hostname. Keep the API internal and access it through port-forwarding or an authenticated management endpoint.

Set `global.sourceUrl` to the source for the deployed Nexus build. It defaults to the upstream repository. Set it to a fork or a commit-specific URL for customized deployments. The chart passes it to Paper, Velocity and the control plane. Players can run `/source` in-game or use the dashboard footer. [Dashboard configuration](web.md)

For the dashboard, set `auth.web.origin` to its exact HTTPS origin and create `nexus-web-jwt/private-key.pem` with a separate signing key. Pass Microsoft or Stripe credentials via `controlplane.env` Secret references. Route the dashboard's Connect and Stripe webhook paths to the control-plane Service. [Dashboard setup](web.md)

## Upgrade notes

- **Official realms.** Set `officialServers` in Helm values and upgrade the control plane before rolling the Paper image. The development examples are disabled. Use `nexusctl realms list` to verify provisioning. [Realm operations and session stats](realms.md)

- **Order.** Upgrade the control plane before the Paper runtime image. A new agent publishes results on `nexus.match.result.<id>` and falls back to `nexus.match.result` while the stream does not capture the per-server subject yet. An agent older than the control plane keeps working unchanged.
- **Workload tokens.** Tokens issued before expiry existed keep working for one token lifetime after the upgraded control plane first reconciles their server. Lobby and Persistent pods gain a token file mount, so the operator replaces them once they are empty. A pod still running an older agent after that window loses control-plane access until it restarts. Raise `auth.workloadTokenTTL` for the transition if pods cannot roll within a day.
- **Results.** `ReportMatchResult` succeeds only after JetStream stored the result. With the broker unavailable the game plugin's outbox retries with the same result ID instead of the agent buffering it.
- **MinIO policies.** Existing per-world policies gain the two version actions on the next credential scan. Nothing needs to be reissued.
- **Storage records.** Existing B2 and MinIO worlds get their issued key and bucket recorded on the next credential scan, taken from the current configuration. Change `s3.b2.bucketID` only after that scan has run.
- **Official moderation with shared broker roles.** Provision `nexus-nats-official` before upgrading. For external NATS, grant the new official login the two moderation subscriptions and remove those subscriptions from the shared agent login. The bundled broker picks up its revised grants on rollout. Replaced official game and realm pods then read the new Secret. Plan for a short period relying on Paper's periodic punishment checks while existing pods drain.
- **Per-server broker credentials** are off by default. Enable them in a maintenance window. The bundled broker restarts without the role-wide workload users, so running game pods lose broker connectivity and heartbeats until the operator replaces them with pods that mount individual Secrets. The operator replaces a pod once it is empty. Set `nexus.jcedeno.us/force-update=true` on servers that must switch sooner.
- **Upgrading an existing per-server deployment.** For external NATS, provision `system.url` and its permissions before rolling the control plane. Secrets are labelled on the first reconciliation and existing connections reconnect to pick up the new grants. When rotating the password of a running server, arrange a pod replacement so both the agent and Paper load the new URL. For a persistent world, hibernate and wake it to let the operator verify the final snapshot before replacing the pod.
- **Legacy snapshot cleanups.** Pending rows with no stored bucket require a verified original storage target before the worker will purge them. Check the cleanup log and `snapshot_cleanups.document.last_error` after upgrading.
- **Matchmaking.** The control plane applies the player and regional queue indexes at startup. Existing tickets and reservations stay in place. The migration also indexes ticket writes from earlier replicas during the rollout.

## Enable burst

Set `autoscaler.enabled: true` and enable one of the example NodePools after adapting provider region, plan, image, real hourly price and maximum nodes. Create the provider credential Secret with keys `apiToken` and `firewallID` and the overlay bootstrap Secret with key `token` for k3s and `tailscaleAuthKey` when using Tailscale. Use a scoped k3s join token and a dedicated overlay identity. Verify Vultr’s numeric OS ID or Linode’s cloud-init image slug and the cloud firewall before enabling a pool. Set `bootstrap.k3sVersion` to the exact compatible k3s agent release and size `nexus.jcedeno.us/allocatable-millicpu` for allocatable CPU after host reservations. Inspect failures with `kubectl events -n default --for NodePool/NAME`. Keep `nexus.jcedeno.us/burst=true:NoSchedule` on burst nodes and the `nexus.jcedeno.us/pool=burst` label.

Start with `--dry-run`, check logs against a known unschedulable game pod, and explicitly set the overall node and hourly limits before enabling provisioning. Check join, labels, taints, image pulls, game scheduling, drain, and provider instance deletion with a single canary node. Monitor both actual provider usage and the dashboard estimate. [Scaling and incident runbooks](operations.md)
