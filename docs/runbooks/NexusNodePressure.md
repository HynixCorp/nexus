# A cluster node reports memory, disk or PID pressure

**Alert** `NexusNodePressure` · **Grafana** Nexus network

A node reports memory, disk or PID pressure for five minutes. Compare affected pods and node conditions.

**Likely causes.** Filesystem exhaustion, excessive pod density or a runaway process.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl describe node "$NODE"
kubectl get pods -A -o wide --field-selector spec.nodeName="$NODE"
```

Cordon the affected node to stop new placements. Add healthy capacity, finish active matches and confirm world receipts before eviction. Recheck kubelet conditions before uncordoning.

## Escalation

Page infrastructure if multiple nodes are affected or eviction threatens a persistent world.
