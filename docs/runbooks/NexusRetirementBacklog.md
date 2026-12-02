# A snapshot world has remained in retirement for 15 minutes

**Alert** `NexusRetirementBacklog` · **Grafana** Nexus realms

A snapshot server has remained in Draining, Stopping or Hibernating for 15 minutes. Inspect admission, players and the pinned retirement receipt.

**Likely causes.** Active match, unacknowledged drain, object-store outage, or receipt with a different retirement ID.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl -n "$NS" describe mcs "$SERVER"
kubectl -n "$NS" logs "$POD" --since=30m
kubectl -n "$NS" logs deployment/"$REL"-operator --since=30m
```

Let occupied servers finish. For an empty server, compare the pinned pod UID and retirement ID with latest.json. Correct reader/writer access and allow reconciliation to complete. Preserve finalizers and the source pod.

## Escalation

Page operator and storage owners if the pod disappeared or recovery cannot confirm the receipt.
