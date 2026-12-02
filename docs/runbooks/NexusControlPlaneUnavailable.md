# Control plane has no ready replicas

**Alert** `NexusControlPlaneUnavailable` · **Grafana** Nexus network

Kubernetes reports zero available API replicas or Prometheus has no successful API scrape. Look at Ready API replicas and target discovery.

**Likely causes.** Readiness depends on the DB, broker and synchronized caches. A broken Service selector or monitor also removes targets.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl -n "$NS" get deployment "$REL-controlplane"
kubectl -n "$NS" describe deployment "$REL-controlplane"
kubectl -n "$NS" logs deployment/"$REL"-controlplane --since=20m
```

Inspect pod events and readiness errors. Restore the failing dependency or the previous compatible image. Test the writer service and a representative authenticated API request before resuming changes.

## Escalation

Page platform and the database or broker owner if their readiness checks fail.
