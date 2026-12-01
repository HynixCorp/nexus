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

## Upgrade and roll back

1. Record the current Helm revision, image tag, CRD versions, Postgres backup point and NATS health. Retain recent world snapshots. Verify the new tag and chart checksum.
2. Render the new chart with the exact site values. Inspect changes to images, resource requests and fleet caps. Apply CRD updates before the Helm upgrade and wait for establishment.
3. Schedule control-plane migration and proxy changes. Use `helm upgrade --install ... --wait` with the release image tag. Observe controller readiness, database migrations, JetStream and the operator Lease. Existing game pods can continue until the operator next replaces them.
4. Smoke-test API health, a lobby join, a minigame assignment, and hibernation/wake of a canary world. Watch queue times, TPS and unexpected node provisioning during rollout.
5. If rollback is needed, check schema and data compatibility first. `helm rollback nexus REVISION -n nexus --wait` rolls back Helm-managed resources. Plan database or CRD recovery separately with the corresponding backup and migration history.

## Incident checklist

- Confirm scope and affected routes. Record the first alert and last known healthy time.
- Freeze unrelated rollouts and identify the current release, pool or dependency involved.
- Preserve logs and events while available. Include a failing request or trace and its relevant conditions.
- Mitigate the smallest affected layer. For world storage failures, preserve existing snapshots and check upload safety before touching game pods.
- Verify recovery with a real join or representative API workflow and check that queues and pending pods are clearing.
- Record contributing changes, data impact and a tested follow-up action.
