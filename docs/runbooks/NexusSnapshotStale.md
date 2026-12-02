# Running snapshot world missed two configured backup intervals

**Alert** `NexusSnapshotStale` · **Grafana** Nexus realms

A Ready world with backups enabled missed two backup intervals plus five minutes of grace. Young and hibernated worlds are filtered out.

**Likely causes.** Repeated capture failures, a hung upload, or a status annotation the operator could not persist.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl -n "$NS" describe mcs "$SERVER"
kubectl -n "$NS" logs "$POD" --since=30m
nexusctl servers get "$SERVER"
```

Compare the CR timestamp with latest.json from the pinned bucket. If storage is healthy, schedule a clean stop after players leave and verify the matching final receipt. Check the next online save after wake.

## Escalation

Escalate to world storage when the last verified snapshot exceeds the published RPO.
