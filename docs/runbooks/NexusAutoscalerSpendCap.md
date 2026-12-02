# Reserved spend has reached 90% of the hourly cap or exceeds a zero cap

**Alert** `NexusAutoscalerSpendCap` · **Grafana** Nexus network

Estimated reservations reach 90% of the configured hourly cap, or spend is positive with a zero cap. Check pool costs and the cap together.

**Likely causes.** Traffic surge, stuck reservations, unexpectedly expensive node mix or delayed deprovisioning.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl get nodepools -o wide
kubectl -n "$NS" logs deployment/"$REL"-autoscaler --since=30m
nexusctl queues list
```

Reconcile provider inventory against CR status and dedicated headroom. Reduce idle buffers within service targets and allow empty nodes to drain. Obtain budget-owner approval before raising a spend cap.

## Escalation

Notify infrastructure and the budget owner with hourly estimate, provider inventory and blocked demand.
