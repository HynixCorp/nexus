# A database outbox has over 100 pending rows

**Alert** `NexusOutboxBacklog` · **Grafana** Nexus network

A SQL outbox exceeds 100 due rows for ten minutes. Counts stop at 1001. Check which table is growing.

**Likely causes.** Failed event publication, leader unavailable, webhook delivery retries, or slow ACK writes.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl -n "$NS" logs deployment/"$REL"-controlplane --since=20m
kubectl -n "$NS" get lease
```

Check the publishing worker and destination first. Restore the destination or credential and let the existing worker retry. Keep queued rows and their idempotency keys until delivery completes.

## Escalation

Escalate to the worker owner with outbox name, first error and trend.
