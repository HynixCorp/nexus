# Stripe callback processing is failing or callback validation repeatedly fails

**Alert** `NexusWebhookFailures` · **Grafana** Nexus revenue

Stripe callbacks returned server errors or repeated invalid-request responses. Inspect the HTTP status and first affected delivery.

**Likely causes.** Stripe retrieval failed, PostgreSQL failed to commit, or signature/endpoint mode configuration changed.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl -n "$NS" logs deployment/"$REL"-controlplane --since=20m
kubectl -n "$NS" rollout history deployment/"$REL"-controlplane
```

Compare the endpoint mode and signing-secret version to Stripe configuration. Fix the underlying error. Replay the original signed event through Stripe delivery tools and verify one credit for the order.

## Escalation

Notify payments on-call for confirmed customer charges without fulfillment.
