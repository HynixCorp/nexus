# A durable result consumer has over 100 outstanding messages

**Alert** `NexusJetStreamLag` · **Grafana** Nexus network

A result consumer has over 100 undelivered or unacknowledged messages for ten minutes. Identify the stream and durable from the alert.

**Likely causes.** Consumer worker unavailable, poison event retrying, or database writes cannot commit.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
nats consumer info "$STREAM" "$CONSUMER"
kubectl -n "$NS" get lease
kubectl -n "$NS" logs deployment/"$REL"-controlplane --since=20m
```

Use the authenticated NATS context. Check redeliveries and the last acknowledged sequence. Restore consumer connectivity or its dependent store. Keep the durable cursor and stream intact. Verify pending depth falls.

## Escalation

Page the broker and owning result processor with stream, durable and acknowledgement floor.
