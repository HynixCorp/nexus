# Oldest unassigned ticket exceeds two minutes

**Alert** `NexusMatchmakingStalled` · **Grafana** Nexus matchmaking

The oldest eligible unassigned ticket is over two minutes old for two minutes. This signal remains useful when assignments stop.

**Likely causes.** Missing joinable fleet, oversized party, exhausted burst cap or stale server heartbeats.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
nexusctl queues list
kubectl -n "$NS" get mcf,mcs -o wide
kubectl get nodepools
```

Check the specific queue and available seats. Replenish its ready buffer when there is node headroom. Check NATS freshness if the fleet looks ready but assignments stall.

## Escalation

Escalate to the matchmaking owner if compatible seats exist and the queue still grows.
