# Primary SQL health query is absent

**Alert** `NexusPostgresPrimaryUnavailable` · **Grafana** Nexus network

No successful primary SQL health query is visible. Check streaming replicas and the CNPG PodMonitor target.

**Likely causes.** Primary election, inaccessible volume, failed SQL exporter query or monitor label mismatch.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl cnpg status "$REL-postgres" -n "$NS"
kubectl -n "$NS" get pods -l cnpg.io/cluster="$REL-postgres" -o wide
kubectl -n "$NS" get endpointslice -l kubernetes.io/service-name="$REL-postgres-rw"
```

Inspect CNPG conditions, endpoints and recent events. Allow managed failover. Verify writer connectivity using the application DSN and a read-only SELECT. Check the Prometheus target if SQL succeeds.

## Escalation

Page database on-call before any manual promotion or WAL recovery.
