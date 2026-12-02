# Recover PostgreSQL to a point in time

## Configure the recovery window

Install CloudNativePG and the matching Barman Cloud CNPG-I plugin. Create a dedicated encrypted S3 bucket or prefix for each production installation. The writer identity needs list, read, write and delete privileges there for archiving and retention. Keep drill read credentials separate. Make the bucket lifecycle at least as long as the configured recovery window, and protect a second copy against accidental deletion.

```yaml
postgres:
  cnpg:
    enabled: true
    backups:
      enabled: true
      destinationPath: s3://company-backups/nexus-eu1/
      credentialsSecret: nexus-postgres-backup
      retentionPolicy: 30d
      schedule: "0 0 2 * * *"
      archiveTimeout: 5min
```

Populate the named Secret with `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY` through the site's secret manager. Set `endpointURL` for an S3-compatible service. The schedule has six fields, starting with seconds. The chart requests an immediate first base backup, schedules subsequent ones and enables continuous WAL archiving. Confirm the first backup completes and WAL continues advancing. The recovery window reaches back only as far as a usable base backup with uninterrupted archived WAL. [Barman plugin configuration](https://cloudnative-pg.io/plugin-barman-cloud/docs/usage/)

```sh
kubectl -n "$NS" get scheduledbackup,backup,objectstore
kubectl cnpg status "$REL-postgres" -n "$NS"
kubectl -n "$NS" get cluster "$REL-postgres" -o yaml
```

## Quarterly isolated rehearsal

1. Start the recovery timer. Record the source cluster name, PostgreSQL image including major version and extensions, database, storage size and timezone. Pick a UTC target bracketed by two known committed operations. Record their journal keys, expected wallet balances and commit order. For a planned drill, use two ordinary test-account adjustments in a non-production copy. Force a WAL switch there or wait for the segment to archive. Verify a completed base backup predates the target.
2. Use an isolated namespace or recovery cluster with separate Secrets, no production DNS, no Nexus workers, no Stripe callbacks and no access to production JetStream. Copy the ObjectStore configuration with a **read-only** archive identity; omit its retention policy in the recovery namespace. Set `serverName` to the original CNPG cluster name and `targetTime` to the chosen timestamp with its UTC offset. Size the PVC for the full source instance. Verify the cluster name is new before creating this resource. For example, substitute site values in this manifest.

```yaml
apiVersion: postgresql.cnpg.io/v1
kind: Cluster
metadata:
  name: nexus-drill
  namespace: nexus-recovery
spec:
  instances: 1
  imageName: <same-postgres-image-as-source>
  storage: {size: 20Gi}
  bootstrap:
    recovery:
      source: production-archive
      recoveryTarget:
        targetTime: "2026-12-02 22:08:18.730923+00"
  externalClusters:
    - name: production-archive
      plugin:
        name: barman-cloud.cloudnative-pg.io
        parameters:
          barmanObjectName: archive-readonly
          serverName: nexus-postgres
```

3. Watch the recovery Job and instance logs. If the target cannot be reached, preserve the logs, recheck base backup/WAL continuity and create a fresh drill cluster at a reachable point. The new cluster has no archive writer configured.

```sh
kubectl -n nexus-recovery get cluster,pods,jobs
kubectl -n nexus-recovery wait cluster/nexus-drill --for=condition=Ready --timeout=60m
kubectl cnpg status nexus-drill -n nexus-recovery
```

4. Connect through the drill writer using an authorized restored role with SELECT on economy tables and views. Supply its DSN via the secret manager as `NEXUS_DATABASE_URL`. Confirm the endpoint/database identity before checking the ledger. The query reconciles wallet balances with grouped journal deltas, verifies nonnegative balances and per-currency zero-sum postings, and exits nonzero on a mismatch or missing schema. A self-consistent but out-of-date restore can pass this check. Verify the two bracketing operations independently.

```sh
psql "$NEXUS_DATABASE_URL" -Xc 'select current_database(), inet_server_addr(), pg_is_in_recovery()'
nexusctl economy verify-ledger -timeout 10m
psql "$NEXUS_DATABASE_URL" -X -v first="$BEFORE_KEY" -v second="$AFTER_KEY" <<'SQL'
SELECT operation_key,coins,gems FROM economy_journal
 WHERE operation_key IN (:'first', :'second') ORDER BY id;
SQL
```

5. Require the first key with the expected amount, absence of the second, and a successful verifier exit. Record target UTC, chosen base backup, archive delay, bytes restored, WAL replay time and time to successful verification. For a drill, keep the report and remove only the disposable recovery namespace under the site's cleanup policy. For a real failover, fence the old writer and workers first, restore broker/world dependencies to a consistent state and reconcile payments after the target. Configure **new** archive storage and verify new WAL/base backups before admitting production traffic.

## Repeatable local evidence

With `initdb`, `pg_ctl`, `pg_basebackup`, `psql` and `nexusctl` on PATH, run the following from the repository root. The script uses a private Unix socket and two disposable PostgreSQL data directories. It exercises physical backup, WAL replay to a timestamp, promotion, a post-base-backup journal change and detection of a later inconsistent wallet. It also checks the recovered balance against its expected value.

```sh
docs/runbooks/test-postgres-pitr.sh
```

The December 2, 2026 rehearsal used PostgreSQL 18.3. The base balance was 13, WAL replay recovered 15 and the later 999 balance was excluded. Production recovery timing, object-store IAM and the CNPG recovery Job require the site rehearsal above.
