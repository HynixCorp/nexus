# Initial backend joins fail

**Alert** `NexusProxyJoinBurn` · **Grafana** Nexus network

Authenticated sessions end before they reach any backend. Compare the joins SLI with lobby availability and failures by proxy pod.

**Likely causes.** Empty lobby, forwarding-secret mismatch, unreachable pod IP, stale registry or a failing proxy revision.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl -n "$NS" logs deployment/"$REL"-proxy --since=15m
nexusctl servers list
nexusctl servers resolve "$HOST"
```

Try one authorized client on the base host and one on the affected route. Direct new TCP flows to a healthy edge and retain live connections. Check lobby endpoints, Velocity forwarding and game ingress.

## Escalation

Page the edge owner. Include route, proxy pod and first failing backend phase.
