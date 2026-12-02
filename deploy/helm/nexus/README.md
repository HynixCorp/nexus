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
| `nexus-web-jwt/private-key.pem` | Optional separate Ed25519 PKCS#8 browser key when `auth.web.origin` enables the dashboard API. |
| `nexus-proxy-token/NEXUS_TOKEN` | Velocity. Use a signed `proxy:*` token for multiple replicas. |
| `nexus-runtime/NEXUS_VELOCITY_SECRET` | Velocity and Paper modern forwarding. Supply one long random string. |
| `nexus-postgres/dsn` | Control plane. A PostgreSQL DSN for the app database, with TLS settings appropriate to your server. |
| `nexus-nats-controlplane`, `nexus-nats-proxy`, `nexus-nats-agent`, `nexus-nats-lobby` | Each contains `NEXUS_NATS_URL` for its own broker user. For bundled NATS, add a raw `password` key matching that URL. The `agent` and `lobby` Secrets are unused with `nats.perServer.enabled`. |
| `nexus-nats-official` | Required when official moderation is enabled and the chart uses shared broker roles. Set `NEXUS_NATS_URL` for the `official` user and add the matching raw `password` key for bundled NATS. |
| `nexus-nats-workload-auth/account.seed`, `curve.seed` | Control plane, only with `nats.perServer.enabled`. Create both with `controlplane nats-keys <new-directory>` and put the printed public keys in `nats.perServer.issuer` and `nats.perServer.xkey`. |
| `nexus-b2-admin`, `nexus-minio-admin`, or `nexus-snapshot-writer` | Select the issuer with `s3.snapshotIssuer`. Supply `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY` for the selected issuer. |
| `nexus-snapshot-reader` | Same AWS key names. Operator manifest reads for `servers/*/latest.json`. Optional when the operator has a suitable AWS workload identity. |
| `nexus-template-reader` | Same AWS key names. Read-only access to S3 templates and maps. Required for templates with S3 files. |
| Secret named by `s3.snapshotCleanupSecret` | Same AWS key names. Optional. Lets the control plane list and delete object versions beneath `servers/` to purge deleted worlds on stores other than bundled MinIO. |
| `nexus-postgres-auth/username`, `password` | Optional CNPG cluster bootstrap. Use a `kubernetes.io/basic-auth` Secret. |

Set `auth.runtime.inline.enabled` to have Helm create the forwarding Secret from a supplied value. Helm stores rendered Secrets and submitted values in release history. Schedule coordinated restarts when rotating forwarding or service credentials, and hibernate persistent worlds gracefully before recycling their pods. The control plane issues per-instance API and snapshot Secrets. [Credential setup and permission matrix](../../../docs/deployment.md)

## Values

[Base values](values.yaml) · [Development override](values-dev.yaml) · [Production override](values-prod.yaml)

| Value | Use |
| --- | --- |
| `global.imageRegistry`, `global.imageTag` | Change the common image prefix and tag for the Nexus service images, Velocity and Paper. Pin a published release in production. |
| `global.imagePullPolicy`, `global.imagePullSecrets` | Pull policy and Secret references on Helm-managed pods. Operator-managed game pods need a public runtime image, a node registry credential, or an image mirror. |
| `global.playDomain` | Base address for Minecraft and dedicated server names. Point this and its wildcard at the Velocity edge. |
| `auth.web.origin` | Enable web authentication and billing endpoints for this exact dashboard origin. Pass Microsoft and Stripe settings through `controlplane.env` with Secret references. |
| `controlplane`, `operator`, `autoscaler`, `proxy` | Image basename, process arguments, extra environment entries, pods' annotations, placement and resources. The control-plane Deployment uses Recreate and accepts at most one replica while matchmaking tickets are in memory. |
| `operator.dataSize` | Maximum size of a game server's ephemeral `/data` volume. Size this for restore staging and accumulated world data. |
| `operator.credentialWait` | Deadline for warning about missing workload credentials. Snapshot servers wait for a writer before booting. |
| `operator.pdb`, `proxy.pdb` | Voluntary disruption limits. Proxy budgeting applies to Deployments. |
| `autoscaler.enabled`, `autoscaler.args` | Run the burst controller. Set `--dry-run`, `--max-burst-nodes` and `--max-hourly-milliusd` to stage and bound spending. |
| `proxy.kind`, `proxy.hostPort`, `proxy.service` | Use LoadBalancer TCP 25565 or set `DaemonSet` and `hostPort: true` for one listener per selected edge node. HostPort requires namespace admission to allow it. |
| `proxy.hpa` | Deployment-only CPU autoscaling. Requires Metrics Server and CPU requests. A new proxy affects subsequent connections. |
| `postgres.dsnSecret`, `postgres.cnpg` | Connect to any PostgreSQL or create a cluster with the separately installed CloudNativePG operator. The CNPG writer Service is `<release>-postgres-rw`. Enable scheduled base backups and WAL archiving with `postgres.cnpg.backups` and the Barman Cloud plugin. [Recovery drill](../../../docs/runbooks/postgres-pitr.md) |
| `nats.enabled`, `nats.storage` | Single-node JetStream with a persistent volume. The prod overlay uses an external JetStream service. |
| `nats.credentials` | The four named role Secret references used with bundled or external JetStream. |
| `nats.perServer` | Per-server broker logins authorized by the control plane through a NATS auth callout. Each game pod may publish only its own heartbeat, results and `nexus_servers` key. Off by default. |
| `global.sourceUrl` | Corresponding source URL for the Paper and Velocity `/source` commands and the dashboard footer redirect. Defaults to the Nexus repository. |
| `auth.moderation.officialServers` | Enables Paper moderation for network-operated lobbies, Minigame fleets and official realms by default. Legacy `auth.paperModeration` overrides this value when set. `auth.moderation.playerServers` must be false. |
| `auth.workloadTokenTTL` | Lifetime of issued workload tokens, `24h` by default. Renewed at half-life and reloaded by running pods. |
| `controlplane.regionPlans` | Placement catalog: each region a player may request, mapped to the lowest plan allowed there. Empty disables region selection by players. |
| `s3.endpoint`, `s3.bucket`, `s3.region`, `s3.snapshotIssuer` | Configure snapshot and template storage. The external issuer defaults to `disabled`. Set `b2` and `s3.b2.bucketID`, `minio`, or explicitly opt in to `shared`. |
| `minio.enabled` | Bundled MinIO creates the dev bucket, configures the read-only identities and selects the MinIO issuer. The local bootstrap builds and imports its image from `deploy/local/minio`. |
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

With Nexus CRDs installed, add `monitoring.enabled=true` and `monitoring.labels.release=monitoring` to the Nexus install. The values configure kube-state-metrics to export player counts, phases, and lifecycle timestamps. The dashboard uses those metrics for wake latency from pod creation to readiness, agent metrics for TPS, and autoscaler metrics for node counts and estimated spend. Choose the Prometheus data source and namespace in Grafana. [SLOs, alert runbooks and upgrades](../../../docs/operations.md) Autoscaler panels populate when cloud pools are enabled and reporting.

## Defaults and upgrade behavior

The base chart keeps one warm lobby and one joinable server for each public game queue. The laptop overlay runs only the lobby by default. Start with the lobby and enable other fleets as capacity is available. Templates and fleets have stable names within the namespace. Changing the Paper tag updates the template used when the operator creates game pods, and existing servers follow the operator's drain and restart policy. Keep PVCs and object storage independent of the Helm release lifecycle.
