# Slow matchmaking assignments

**Alert** `NexusMatchmakingWaitBurn` · **Grafana** Nexus matchmaking

Committed assignments exceed the 30-second ticket wait budget. Compare p95 and oldest waiting ticket with fleet readiness.

**Likely causes.** Game capacity is full, a fleet lacks eligible regional seats, or dispatch is slow.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
nexusctl queues list
kubectl -n "$NS" get mcf,mcs -o wide
```

Inspect game, party size and region. Add compatible ready capacity within the existing pool budget. Let running matches finish. Confirm new tickets receive assignments in time.

## Escalation

Page matchmaking and fleet owners with affected modes, regions and oldest wait.
