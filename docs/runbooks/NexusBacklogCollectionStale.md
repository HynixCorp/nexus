# Backlog telemetry has stopped updating

**Alert** `NexusBacklogCollectionStale` · **Grafana** Nexus network

The control-plane leader stopped collecting backlog measurements. Inspect the source label and live lease.

**Likely causes.** No leader, JS stream info/list permissions missing, SQL sampling timed out, or target discovery failed.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl -n "$NS" get lease
kubectl -n "$NS" logs deployment/"$REL"-controlplane --since=20m
```

Find “backlog sampling failed” in the leader log. Confirm stream and outbox access under its existing role. Restore credentials or service connectivity, and verify the last-observed timestamp advances twice.

## Escalation

Escalate to the control-plane owner after three failed collection periods.
