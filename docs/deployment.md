# Deploy Nexus to dedicated k3s and cloud burst

Run the k3s control plane, the Nexus control plane, operator and Velocity edge on owned nodes. Add Vultr or Linode game nodes only when demand exceeds schedulable dedicated capacity. Keep the Postgres writer, JetStream quorum and snapshot storage reachable from their consumers during edge or burst outages. [Infrastructure setup](infrastructure.md) · [Chart values](../deploy/helm/nexus/README.md)

## Prepare the cluster and dependencies

1. Bootstrap the dedicated nodes with the Ansible inventory and playbook under `deploy/ansible`. Establish an overlay route from burst VMs to the k3s join endpoint. Restrict API and node traffic to trusted management and overlay networks.
2. Confirm dedicated nodes are labeled `nexus.jcedeno.us/pool=dedicated`. To support region and pool placement, set `topology.kubernetes.io/region` and `nexus.jcedeno.us/node-pool` to the corresponding NodePool's values. Keep dedicated capacity for controllers and proxies before sizing warm fleets.
3. Provision PostgreSQL with TLS and a backup schedule. With CloudNativePG, install its operator first and set `postgres.cnpg.enabled: true`. Use the CNPG writer Service in the Nexus DSN and create the bootstrap Secret described in the chart.
4. Provision NATS with JetStream and persistent storage. Provide credentials and a URL reachable by control-plane, operator, proxy, and game pods. Set up clustering and backup according to your deployment's recovery objective.
5. Create an S3-compatible bucket for snapshots and templates in R2, B2, or another compatible service. Give game pods the object permissions to read and write snapshots and prune old versions. Apply provider retention and replication independently of the game's own snapshot rotation.
6. Arrange a TCP route to Velocity. The default LoadBalancer Service on 25565 uses k3s ServiceLB. The prod overlay places Velocity on dedicated nodes labeled `svccontroller.k3s.cattle.io/enablelb=true` with `externalTrafficPolicy: Local`. Advertise edge addresses with ready proxy endpoints. When using a different load balancer, adapt the proxy node selector. In hostPort mode, select edge nodes explicitly and route to those nodes with a TCP load balancer or DNS. Point both `play.<domain>` and `*.play.<domain>` at healthy edges. Set any DNS proxy provider to DNS-only unless it supports arbitrary Minecraft TCP traffic.

## Provision namespace credentials

Use your secret manager to create the listed Secrets, or import files from a private directory. Example key generation and import:

```sh
kubectl create namespace nexus
umask 077
nexusctl tokens keygen -out /secure/nexus/jwt.pem
openssl rand -hex 32 | tr -d '\n' > /secure/nexus/forwarding
nexusctl tokens mint -key /secure/nexus/jwt.pem -role proxy -id edge -ttl 168h \
  | tr -d '\n' > /secure/nexus/proxy-token
nexusctl tokens mint -key /secure/nexus/jwt.pem -role lobby -id lobby -ttl 168h \
  | tr -d '\n' > /secure/nexus/lobby-token

kubectl -n nexus create secret generic nexus-jwt --from-file=private-key.pem=/secure/nexus/jwt.pem
kubectl -n nexus create secret generic nexus-proxy-token --from-file=NEXUS_TOKEN=/secure/nexus/proxy-token
kubectl -n nexus create secret generic nexus-runtime \
  --from-file=NEXUS_TOKEN=/secure/nexus/lobby-token \
  --from-file=NEXUS_VELOCITY_SECRET=/secure/nexus/forwarding \
  --from-file=AWS_ACCESS_KEY_ID=/secure/nexus/s3-access-key \
  --from-file=AWS_SECRET_ACCESS_KEY=/secure/nexus/s3-secret-key
kubectl -n nexus create secret generic nexus-postgres --from-file=dsn=/secure/nexus/postgres-dsn
kubectl -n nexus create secret generic nexus-nats --from-file=NEXUS_NATS_URL=/secure/nexus/nats-url
```

Use raw values without line endings for DSNs, URLs, passwords and tokens. The PEM file uses its normal line endings. Schedule token rotation before expiry and coordinate restarts. Limit reads of the signing key and Secrets in the namespace. Install a dedicated registry pull credential on nodes if the Paper image is private. [Secret keys and overrides](../deploy/helm/nexus/README.md#required-secrets)

## Install and verify

Check out a release, or unpack its chart from the GitHub release assets. Put site values in a private, versioned deployment repository. Example site values:

```yaml
global:
  imageTag: v0.1.0
  playDomain: play.your-domain.example
s3:
  endpoint: https://your-account.r2.cloudflarestorage.com
  bucket: nexus-prod
  region: auto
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

## Enable burst

Set `autoscaler.enabled: true` and enable one of the example NodePools after adapting provider region, plan, image, real hourly price and maximum nodes. Create the provider credential Secret with keys `apiToken` and `firewallID` and the overlay bootstrap Secret with key `token` for k3s and `tailscaleAuthKey` when using Tailscale. Use a scoped k3s join token and a dedicated overlay identity. Verify Vultr’s numeric OS ID or Linode’s cloud-init image slug and the cloud firewall before enabling a pool. Keep `nexus.jcedeno.us/burst=true:NoSchedule` on burst nodes and the `nexus.jcedeno.us/pool=burst` label.

Start with `--dry-run`, check logs against a known unschedulable game pod, and explicitly set the overall node and hourly limits before enabling provisioning. Check join, labels, taints, image pulls, game scheduling, drain, and provider instance deletion with a single canary node. Monitor both actual provider usage and the dashboard estimate. [Scaling and incident runbooks](operations.md)
