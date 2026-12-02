# Slow control-plane RPCs

**Alert** `NexusAPILatencyBurn` · **Grafana** Nexus network

More RPCs than the budget permits take over 500 ms. Inspect the latency histogram grouped by procedure and compare with the previous release.

**Likely causes.** Slow SQL, saturated CPU, blocked catalog reads, or request bursts.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl -n "$NS" logs deployment/"$REL"-controlplane --since=20m
kubectl -n "$NS" top pod -l app.kubernetes.io/component=controlplane
```

Check pod CPU, pool headroom and PostgreSQL activity before scaling. Route an expensive workload away or reduce its concurrency, then repeat its normal API call.

## Escalation

Page the API owner with the slow methods, pod utilization and database wait events.
