# Verified payments need reconciliation

**Alert** `NexusStripeMismatchReview` · **Grafana** Nexus revenue

A verified Stripe payment was held for operator review. Inspect the new review count and UTC event time.

**Likely causes.** Provider amount, currency, product or invoice shape differs from the stored order.

## Investigate and mitigate

Use the namespace and release from the alert as `NS` and `REL`. Set the other shell variables to the affected objects identified in Grafana. Use the authorized on-call context.

```sh
kubectl -n "$NS" logs deployment/"$REL"-controlplane --since=20m
psql "$READONLY_DSN" -c "SELECT order_id,reason,first_seen,last_seen FROM economy_payment_exceptions ORDER BY last_seen DESC LIMIT 10"
```

Use restricted access to compare the authoritative payment with its order. Preserve the exception and audit trail. Have the payments owner decide fulfillment or refund before any balance adjustment.

## Escalation

Escalate each confirmed mismatch to payments operations with the order ID through its restricted channel.
