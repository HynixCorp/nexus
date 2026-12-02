# Paper server is below 18 TPS or above 50 ms per tick

**Alert** `NexusPaperTickDegradation` · **Grafana** Nexus per-server health

A Ready Paper server stays below 18 TPS or above 50 MSPT for five minutes. Select the server and inspect players and tick time.

**Likely causes.** Hot game logic, chunk generation, GC, CPU contention or snapshot capture.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl -n "$NS" describe mcs "$SERVER"
kubectl -n "$NS" logs "$POD" --since=30m
kubectl -n "$NS" top pod "$POD"
```

Compare other servers on the node and recent plugin releases. Place new matches elsewhere. Capture a bounded profiler sample if configured and let the existing match finish before rotating the pod.

## Escalation

Escalate to the game owner for one template, or infrastructure for node-wide symptoms.
