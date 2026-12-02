# Nexus operations

Start with the Kubernetes context, release, incident start time and affected player routes. Record UTC timestamps, server or fleet IDs, namespace, image tag, and relevant events. Keep player identifiers, claims, DSNs, and credentials out of shared incident notes. [Deployment guide](deployment.md)

## Inspect the network

```sh
kubectl config current-context
kubectl -n nexus get deploy,pods,svc,mct,mcf,mcs -o wide
kubectl -n nexus get events --sort-by=.lastTimestamp
kubectl get nodes,nodepools
kubectl -n nexus logs deployment/nexus-controlplane --since=15m
kubectl -n nexus logs deployment/nexus-operator --since=15m
kubectl -n nexus logs deployment/nexus-proxy --since=15m
```

There are two state sources. Kubernetes conditions show the operator's infrastructure state. The Connect API and JetStream KV show routing and live game state. Cross-check them when a pod appears healthy but players cannot join. Query the specific proxy replica or game pod when a Deployment log only shows one copy.

## Back up a persistent world

1. Identify the server and storage prefix using `nexusctl servers get SERVER_ID` and `kubectl -n nexus get mcs SERVER_ID -o yaml`. The default prefix is `servers/SERVER_ID`.
2. Give players time to leave. Run `nexusctl servers stop -reason 'scheduled backup' SERVER_ID`. Wait for `Hibernated` and confirm the pod is gone. The agent has up to 600 seconds to stop Paper, archive the world, and complete the upload.
3. Read `latest.json` under the prefix. Record the snapshot key, byte length and SHA-256, then verify the object exists and, for a recovery checkpoint, download and hash it. Copy the snapshot and its matching manifest to protected backup storage if it must outlive the normal snapshot retention policy.
4. Keep a matching backup of Postgres for ownership and hostname metadata. Test restoration on an isolated installation with a copied bucket and database.

## Restore a persistent world

1. Schedule a maintenance window. Prevent wake requests by taking the target hostname out of player traffic and pausing starts. DNS caches can outlive the TTL. Inspect the CR as an administrator to confirm it stays hibernated throughout the operation. Preserve the current `latest.json` and current snapshot if available.
2. Place the verified `.tar.zst` under that same server's `snapshots/` prefix using its original RFC3339 timestamp filename. The agent requires archive size, SHA-256 and prefix to match the manifest. Use the matching manifest saved during backup. Its fields are `key`, `size`, `sha256`, and `created_at`.
3. Upload the selected manifest to `latest.json` only after checking the object and with the server still offline. If the bucket supports object versions or conditional writes, preserve the old pointer and fail the write if another process has changed it.
4. Run `nexusctl servers start -reason 'verified snapshot restore' SERVER_ID`. Inspect the agent log as it restores and wait for Ready. Join through an approved route and verify the world, player inventory, and expected spawn. Restore ordinary player traffic after the check.
5. If the restore fails, keep player traffic paused, inspect the agent log and object metadata, and test the selected archive from a separate copy. Record pointer and snapshot versions before attempting another restore.

## Diagnose wake and join failures

| Observation | Checks |
| --- | --- |
| No known route | Check base and wildcard DNS, then run `nexusctl servers resolve HOSTNAME`. For custom domains, check the verification record and target. Resolve with `-ping` or `-login -player UUID` only when testing a request that may wake the server. |
| Hibernated after a status ping | Inspect `wakeOnPing`, the configured cooldown, the hostname used by the client and the response's deny reason. Test an authorized login through Velocity. |
| Pending | Describe the CR and game pod. If the pod is absent, check events for missing issued credentials and inspect the control-plane issuer logs. Check schedulable CPU/RAM, image pull events, region and pool labels, burst taints and PriorityClasses. Inspect autoscaler logs for cap or compatibility decisions. |
| Restoring or Failed | Check the agent logs, object endpoint, credentials, bucket and prefix. Verify a manifest and its snapshot are both present. Check writable /data capacity and stage again after correcting the source. |
| Starting for a long time | Check Paper startup logs, runtime/template plugin names, readiness probe and the first nexus-core heartbeat. Check the pod's memory limit, OOM events and node pressure. |
| Ready but cannot transfer | Check the pod IP and port in the API and proxy registry, game ingress NetworkPolicy, JetStream lifecycle updates, matching modern-forwarding values and the lobby's available capacity. |

## Change capacity

Use Helm values to persist changes to `serverFleets.<name>.spec.buffer`, `maxReplicas`, proxy replicas and node pools. Before raising warm buffers, reserve their requested memory and CPU on dedicated nodes and check joinable capacity. Tune one game at a time and watch its join time and queue size. Lower the buffers during maintenance so the operator can retire surplus idle servers. Check dedicated headroom before draining nodes.

For burst incidents, inspect autoscaler node pools, overall limits and provider inventory. Confirm the overlay routes and k3s join endpoint from a canary node. Estimate spend from nodes times configured prices and compare it with the provider console. A cap of zero blocks new provisioning. Let the autoscaler drain existing nodes so active games and snapshots can complete. [Autoscaler flags and lifecycle](autoscaler.md)

## Production objectives and alerting

Install the Prometheus Operator and kube-state-metrics using the chart's [stack values](../deploy/helm/nexus/kube-prometheus-stack-values.yaml). Enable `monitoring.enabled` and set `monitoring.labels.release` to the label selected by your Prometheus installation. Prometheus must select the namespace for rules and monitors. Grafana's sidecar must watch it for dashboard ConfigMaps. Keep one network per game namespace. Point `monitoring.runbookBaseURL` at the published runbooks for the deployed revision. Verify target discovery in Prometheus and trigger a test notification through your site's Alertmanager receiver.

| 30-day objective | Good event | Default target |
| --- | --- | --- |
| Control-plane availability | Instrumented Connect RPC completes without an internal, unknown, unavailable, deadline or data-loss error | 99.9% |
| Control-plane latency | Instrumented Connect RPC completes within 500 ms | 99% |
| Matchmaking | Committed assignment within 30 seconds of enqueue, counted once per new reservation | 99% |
| Proxy joins | Authenticated session reaches a first backend before disconnect | 99% |
| World saves | Agent periodic, recovery or hibernation write succeeds | 99% |

Each page requires a fast burn above 14.4 times the error budget in **both** 5 minutes and 1 hour, or a sustained burn above 6 times in **both** 30 minutes and 6 hours. The condition must persist for two minutes. Evaluate the full 30-day SLI by summing good and total event increases before division. Short-lived game pods can exit between scrapes, so check persistent retirement state and the committed manifest when evaluating a final save. Zero traffic has no event-based ratio. A separate availability alarm watches ready API replicas/scrapes; the oldest waiting ticket alarm covers a queue where no assignments complete. RPC instrumentation covers the control-plane Connect interceptor. The join SLI begins after Velocity authentication and includes a first lobby/limbo connection. Edge handshake, login-provider outages and a subsequent dedicated-world transfer require a real client canary.

Grafana provisions **Nexus network**, **revenue**, **matchmaking**, **realms**, and **per-server health**. Choose the namespace, then the server where applicable. Revenue uses the growth worker's current UTC-day gauges. Retain each currency in its own minor units. Enable growth analytics to populate this view. Failed scrape targets, disabled integrations and zero events have different meanings. Cert-manager alerts require scraping certificate metrics with their resource namespace preserved. CNPG monitoring targets the instance metrics port; for an external database, configure the provider's primary-availability, replication and backup alarms. The kube-state-metrics node-pressure alert covers every node in the cluster. Outbox gauges count up to 1001 pending rows, including only due work for the growth outbox. The broker sampler reads durable consumer metadata on the raw match, verified match and verified session streams with the control-plane NATS identity. [Alert runbooks](runbooks/)

## Recovery objectives

These are planning targets under healthy archiving and available replacement capacity. Record achieved RPO from the newest verified recoverable write, and achieved RTO from incident declaration to the successful application check.

| State | Target RPO | Target RTO | Acceptance check |
| --- | --- | --- | --- |
| PostgreSQL ownership, routes and economy | 5 min plus WAL upload time with the default archive timeout | 60 min at rehearsed database size | PITR reaches the chosen UTC time, ledger verifies, before/after keys bracket it |
| Active official realm | 5 min plus capture/upload | 30 min per realm at rehearsed archive size | Manifest and archive verify, realm plugin and player state match |
| Other active snapshot worlds | Configured periodic interval (default 15 min) plus capture/upload | 30 min per world | Known server identity wakes with the expected world state |
| Hibernated world | Last confirmed final save | 30 min per world | Receipt matches the original pod and retirement ID, copied archive restores |

A failed archive or disabled periodic save extends the exposure until the next verified commit. Ephemeral matches have no world-recovery objective. Keep independent backups of JetStream configuration, streams, Kubernetes state, Secrets and immutable image versions. Preserve their relationships to the database and world snapshots. [PostgreSQL backup configuration and restore drill](runbooks/postgres-pitr.md)

## World snapshot rehearsal

1. Select a canary of the same template and representative world size. Record a marker in the world and a participating plugin store, and note a player's expected inventory. Observe a successful online snapshot or request a clean stop. Record `latest.json`, object version, size, SHA-256 and the corresponding ownership metadata.
2. Copy the archive and then its manifest to an isolated bucket under the same server prefix. Point a recovery installation at copied metadata and that bucket, using separate broker, hostnames and credentials. Ensure known-snapshot restore is required. Keep original production storage read-only from the drill.
3. Follow [Restore a persistent world](#restore-a-persistent-world) against the recovery installation. Measure time to Ready and first successful join. Verify the marker, inventory and plugin state, then save and wake the recovered world again. Record observed RPO/RTO, template version, archive size and outcome. A failed checksum or foreign prefix must stop restore and preserve existing local state.
4. Run the agent's reproducible snapshot drill from `services/` with `go test ./internal/agent -run 'TestSnapshotRoundTrip|TestFinalSaveAndInterruptedRestore' -count=1`. It restores real compressed archives against an in-memory object store and exercises checksum, size, prefix and retirement checks. Rehearse cloud IAM, bandwidth and a real player join per site.

## Upgrade without interrupting active sessions

1. Record `helm history "$REL" -n "$NS"`, image digests, CRD stored versions, CNPG recovery window and a completed world rehearsal. Reserve surge capacity on separate failure domains for at least two control-plane, operator and proxy replicas and a warm game fleet. Verify healthy NATS, PostgreSQL replication, ready lobby seats and lease renewal. Take a fresh base backup when a schema migration is involved.
2. Render exact old and new site values. Diff CRD schemas, resource requests, pod selectors, image tags and migrations. Ship backward-compatible schema expansions first. Install CRDs explicitly (`kubectl diff -f deploy/helm/nexus/crds`, then approved `kubectl apply -f deploy/helm/nexus/crds`); wait for Established. Preserve served versions and conversion webhooks needed by existing controllers. Migrate stored objects and retire old versions in a later release after all readers upgrade.
3. **Drain the edge before a Helm change that replaces proxy pods.** Put a second healthy independently managed proxy pool behind the same connection-preserving L4 load balancer. Give it unique pod selectors, compatible forwarding/moderation credentials and capacity for all new sessions. For hostPort deployments use separate edge nodes. Test an authenticated lobby and dedicated-world join through the new pool. Disable new connections to the old targets at the balancer while preserving established TCP flows. Disable scale-in or automatic rotation of the old pool during the drain. Observe `nexus_proxy_players` on each old pod and active L4 connections until both reach zero. Long-lived sessions can extend this step indefinitely. An ordinary Deployment update, DNS-only switch or PDB cannot drain live TCP sessions by itself.
4. Run `helm upgrade "$REL" deploy/helm/nexus -n "$NS" -f "$SITE_VALUES" --set-string global.imageTag="$TAG" --wait --timeout 15m` with the validated values and pinned release tag. The control plane rolls with one surge and zero unavailable. Ready replicas serve RPCs while the Kubernetes Lease elects one worker leader. Watch `kubectl -n "$NS" rollout status deployment/"$REL"-controlplane`, `kubectl -n "$NS" get lease -w`, and ready endpoints. The operator also uses leader election. Watch its rollout and lease handoff, fleet status, retirement receipts and reconciliation errors. If the new operator requires a different API contract, phase the controller and control-plane changes in compatible releases.
5. Canary the new Paper template/runtime in a small fleet. Reserve seats before updating the next fleet. Keep `force-update` absent and let occupied or STARTING/IN_GAME servers finish. The operator closes admission and waits for the fresh empty drain acknowledgement before unforced replacement. Watch `kubectl -n "$NS" get mcf,mcs -w` and `nexusctl queues list`. For persistent worlds wait for a matching final receipt. A stalled retirement needs investigation before moving to the next fleet. Respect lifetime policies when scheduling long matches. [Operator replacement contract](operator.md)
6. Run `helm test "$REL" -n "$NS" --logs`. The hook checks API readiness and service endpoints for the operator and enabled proxy/autoscaler. Run a real join, queue assignment, result delivery and canary world hibernate/wake. Shift new connections to the upgraded managed edge, then drain the temporary pool to zero before removal.

## Rollback

Freeze further rollout and record the first failing revision and SLI. Keep a healthy edge accepting new sessions, preserve established connections and let active matches finish. Confirm the previous binary can read current database and CRD state. If it can, drain the edge as above before running `helm rollback "$REL" "$REVISION" -n "$NS" --wait`. Recheck API and operator leases, fleet capacity, `helm test`, a real join and the world receipt. Preserve additive CRD fields and database migrations needed by either revision.

For an incompatible schema, keep a compatible control plane serving while deploying a forward fix. If recovery requires PITR, declare a data-recovery incident, fence writers and follow the isolated restore drill before switching the DSN. Reconcile post-target payments, entitlements, queue messages and world ownership before opening writes. Record any write loss and obtain the incident commander's cutover decision.

## Incident checklist

- Confirm scope and affected routes. Record the first alert and last known healthy time.
- Freeze unrelated rollouts and identify the current release, pool or dependency involved.
- Preserve logs and events while available. Include a failing request or trace and its relevant conditions.
- Mitigate the smallest affected layer. For world storage failures, preserve existing snapshots and check upload safety before touching game pods.
- Verify recovery with a real join or representative API workflow and check that queues and pending pods are clearing.
- Record contributing changes, data impact and a tested follow-up action.
