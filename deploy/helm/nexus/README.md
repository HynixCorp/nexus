# Nexus Helm chart

Requires Kubernetes 1.30 or newer, Helm, and a CNI that enforces NetworkPolicy. For k3s, keep ServiceLB enabled or supply another LoadBalancer implementation. Use a default StorageClass or configure one for each bundled stateful service.

```sh
kubectl apply --server-side -f deploy/helm/nexus/crds
kubectl create namespace nexus
# Create the Secrets listed below before running Helm.
helm upgrade --install nexus deploy/helm/nexus -n nexus --skip-crds \
  -f deploy/helm/nexus/values-prod.yaml -f /secure/nexus/site-values.yaml \
  --wait --timeout 10m
```

Helm can install the bundled CRDs on first install. Apply updated CRD manifests explicitly before upgrades. The production guide walks through infrastructure, Secrets, and smoke checks. For a disposable laptop cluster with generated credentials, use `make dev-k3d`. [Deployment guide](../../../docs/deployment.md) · [Local setup](../../../docs/getting-started.md)

## Required Secrets

Create the Secrets in the release namespace. Keep secret values in an external secret manager or private files and check that key names match the chart.

| Secret and value | Consumer |
| --- | --- |
| `nexus-jwt/private-key.pem` | Control plane. Ed25519 PKCS#8 signing key. Set `auth.jwt.privateKeyPEM` to have Helm create the Secret. |
| `nexus-proxy-token/NEXUS_TOKEN` | Velocity. A signed proxy token. |
| `nexus-runtime/NEXUS_TOKEN` | Game pods created by the operator. Supply a signed lobby token for lobby API calls. |
| `nexus-runtime/NEXUS_VELOCITY_SECRET` | Velocity and Paper modern forwarding. Supply one long random string. |
| `nexus-runtime/AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` | Agent snapshot storage. Dev MinIO uses these for its root account. |
| `nexus-postgres/dsn` | Control plane. A PostgreSQL DSN for the app database, with TLS settings appropriate to your server. |
| `nexus-nats/NEXUS_NATS_URL` | Control plane, operator and Velocity when using the prod overlay. A client URL for external JetStream. |
| `nexus-postgres-auth/username`, `password` | Optional CNPG cluster bootstrap. Use a `kubernetes.io/basic-auth` Secret. |

Set `auth.runtime.inline.enabled` to have Helm create the runtime Secret from supplied fields. Helm stores rendered Secrets and submitted values in release history. Game pods currently use a shared runtime Secret. Schedule coordinated restarts when rotating forwarding credentials or shared runtime tokens, and hibernate persistent worlds gracefully before recycling their pods.

## Values

[Base values](values.yaml) · [Development override](values-dev.yaml) · [Production override](values-prod.yaml)

| Value | Use |
| --- | --- |
| `global.imageRegistry`, `global.imageTag` | Change the common image prefix and tag for the Nexus service images, Velocity and Paper. Pin a published release in production. |
| `global.imagePullPolicy`, `global.imagePullSecrets` | Pull policy and Secret references on Helm-managed pods. Operator-managed game pods need a public runtime image, a node registry credential, or an image mirror. |
| `global.playDomain` | Base address for Minecraft and dedicated server names. Point this and its wildcard at the Velocity edge. |
| `controlplane`, `operator`, `autoscaler`, `proxy` | Image basename, process arguments, extra environment entries, pods' annotations, placement and resources. Keep the control plane at one replica while matchmaking tickets are in memory. |
| `operator.dataSize` | Maximum size of a game server's ephemeral `/data` volume. Size this for restore staging and accumulated world data. |
| `operator.pdb`, `proxy.pdb` | Voluntary disruption limits. Proxy budgeting applies to Deployments. |
| `autoscaler.enabled`, `autoscaler.args` | Run the burst controller. Set `--dry-run`, `--max-burst-nodes` and `--max-hourly-milliusd` to stage and bound spending. |
| `proxy.kind`, `proxy.hostPort`, `proxy.service` | Use LoadBalancer TCP 25565 or set `DaemonSet` and `hostPort: true` for one listener per selected edge node. HostPort requires namespace admission to allow it. |
| `proxy.hpa` | Deployment-only CPU autoscaling. Requires Metrics Server and CPU requests. A new proxy affects subsequent connections. |
| `postgres.dsnSecret`, `postgres.cnpg` | Connect to any PostgreSQL or create a cluster with the separately installed CloudNativePG operator. The CNPG writer Service is `<release>-postgres-rw`. Backups are configured independently of this chart. |
| `nats.enabled`, `nats.storage` | Single-node JetStream with a persistent volume. The prod overlay uses an external JetStream service. |
| `nats.externalURL`, `nats.existingSecret` | External URL or Secret reference. Set `nats.existingSecret.name: ""` to use the literal URL. |
| `s3.endpoint`, `s3.bucket`, `s3.region`, `minio.enabled` | Snapshot and template storage. MinIO creates the dev bucket and overrides the endpoint. The local bootstrap builds and imports the MinIO image from `deploy/local/minio`. |
| `serverTemplates.<name>.spec` | Template fields from the CRD. Disabled entries use `enabled: false`. `spec.image` can override the shared Paper image. |
| `serverFleets.<name>.spec` | Fleet caps, buffer, lobby soft capacity and per-mode settings. Disable an entry with `enabled: false`. |
| `priorityClasses`, `nodePools` | Fixed priority names and optional cluster-scoped NodePools. Install priority classes once per cluster. All example pools start disabled. |
| `networkPolicy` | Game ingress permits proxy packets at 25565 and packets from matching monitoring pods at 9101. Set the monitoring namespace and selector for your installation. |
| `monitoring` | ServiceMonitor, PodMonitor and Grafana dashboard. Enable after installing the Prometheus Operator CRDs. |

## Observability

```sh
helm repo add prometheus-community https://prometheus-community.github.io/helm-charts
helm upgrade --install monitoring prometheus-community/kube-prometheus-stack \
  -n monitoring --create-namespace --version "$MONITORING_CHART_VERSION" \
  -f deploy/helm/nexus/kube-prometheus-stack-values.yaml
```

With Nexus CRDs installed, add `monitoring.enabled=true` and `monitoring.labels.release=monitoring` to the Nexus install. The values configure kube-state-metrics to export player counts, phases, and lifecycle timestamps. The dashboard uses those metrics for wake latency from pod creation to readiness, agent metrics for TPS, and autoscaler metrics for node counts and estimated spend. Choose the Prometheus data source in Grafana. Autoscaler panels populate when cloud pools are enabled and reporting.

## Defaults and upgrade behavior

The base chart keeps one warm lobby and one joinable server for each public game queue. The laptop overlay runs only the lobby by default. Start with the lobby and enable other fleets as capacity is available. Templates and fleets have stable names within the namespace. Changing the Paper tag updates the template used when the operator creates game pods, and existing servers follow the operator's drain and restart policy. Keep PVCs and object storage independent of the Helm release lifecycle.
