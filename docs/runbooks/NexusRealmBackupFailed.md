# A realm online save failed

**Alert** `NexusRealmBackupFailed` · **Grafana** Nexus realms

A periodic online backup failed on SkyBlock, Prison or Lifesteal. Check backup failures and the latest committed save.

**Likely causes.** A participating plugin exceeded its checkpoint timeout, /data lacked staging space, or the archive upload failed.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
nexusctl realms status "$SERVER"
kubectl -n "$NS" describe mcs "$SERVER"
kubectl -n "$NS" logs "$POD" --since=30m
```

Read the first barrier or upload error. Confirm saving resumed, correct storage headroom or credentials, and wait one configured interval for the next successful archive. Arrange an offline save if the RPO is at risk.

## Escalation

Contact the realm plugin owner for checkpoint failures and storage on-call for failed uploads.
