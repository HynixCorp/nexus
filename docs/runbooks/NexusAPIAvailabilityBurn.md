# Control-plane RPC failures

**Alert** `NexusAPIAvailabilityBurn` · **Grafana** Nexus network

The fraction of server-side RPC failures exceeds the short and long burn thresholds. Group requests by code and procedure and identify the first affected method.

**Likely causes.** Connection pool exhaustion, database failover, an unsynced JetStream cache, or a bad release.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl -n "$NS" get endpointslice -l kubernetes.io/service-name="$REL-controlplane"
kubectl -n "$NS" logs deployment/"$REL"-controlplane --since=20m
```

Check PostgreSQL and NATS health and the change timeline. Pause the rollout. Keep healthy replicas serving traffic while recovering the failed dependency. Verify with an authenticated servers list.

## Escalation

Page the control-plane owner. Include UTC onset, method, error code and dependency state.
