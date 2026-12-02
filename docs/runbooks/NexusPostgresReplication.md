# PostgreSQL has missing streaming replicas or over 64 MiB of replay lag

**Alert** `NexusPostgresReplication` · **Grafana** Nexus network

The primary has too few streaming replicas or the largest replay gap is above 64 MiB for five minutes.

**Likely causes.** Replica disconnected, unhealthy disk, high WAL rate or failed replica provisioning.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl cnpg status "$REL-postgres" -n "$NS"
kubectl -n "$NS" get pods -l cnpg.io/cluster="$REL-postgres" -o wide
```

Inspect pg_stat_replication on the primary, retained WAL and replica disk headroom. Restore connectivity or capacity. Wait for replay to catch up before a switchover.

## Escalation

Escalate to the database owner if redundancy stays reduced or primary disk is filling.
