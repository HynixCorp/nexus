# Stripe payments

## Sandbox setup

1. Create a Stripe account and complete account activation before accepting live payments. Open a sandbox in the account picker and get its secret key. Keep sandbox purchases on a staging dashboard and its own PostgreSQL database. Nexus stores Stripe Customer IDs with player accounts, so a database with sandbox bindings would send those IDs to the live account after a key change. [Stripe account registration](https://dashboard.stripe.com/register) · [Stripe API keys](https://docs.stripe.com/keys)
2. Preview the catalog, then create the cash Products and Prices in the sandbox. Supply the API key through a file populated by your secrets manager or through `NEXUS_STRIPE_SECRET_KEY`. The command prints the `stripePrices` YAML mapping to stdout. It needs neither a Nexus token nor a running control plane.

   ```sh
   nexusctl economy stripe bootstrap --dry-run
   nexusctl economy stripe bootstrap --secret-key-file "$STRIPE_KEY_FILE" > stripe-prices.yaml
   ```

   Add `--catalog /path/to/catalog.yaml` when the deployed catalog overrides the bundled offers. The input is the full economy YAML, such as the chart's rendered `catalog.yaml`. Bootstrap creates one managed Product per cash offer using the catalog ID and a Price lookup key based on the offer, currency, amount, and cadence. Reruns reuse active matching objects and can resume a partial run. A new amount creates a new Price. Leave earlier Prices intact while their subscriptions or Checkout orders still use them. If a managed Product or Price is archived, restore it in Stripe before rerunning. Bootstrap scopes its lookups to the account and mode of the supplied key. [Stripe Products](https://docs.stripe.com/api/products/create) · [Stripe Prices](https://docs.stripe.com/api/prices/create)
3. In Stripe Workbench, create an HTTPS **snapshot event** destination at `https://<dashboard-host>/webhooks/stripe` using API version `2025-04-30.basil`. Save the destination's signing secret in the deployment's secret store. Subscribe to these events. [Stripe webhook setup](https://docs.stripe.com/webhooks)

   - `checkout.session.completed` and `checkout.session.async_payment_succeeded`
   - `customer.subscription.created`, `customer.subscription.updated`, `customer.subscription.deleted`, `customer.subscription.paused`, and `customer.subscription.resumed`
   - `invoice.paid` and `invoice.payment_succeeded`
   - `charge.refunded`, `refund.created`, `refund.updated`, and `refund.failed`
   - `charge.dispute.created`, `charge.dispute.updated`, and `charge.dispute.closed`

4. Configure PostgreSQL and browser auth for the dashboard. Paste the complete generated mapping under `economy.config` in Helm values. For a standalone deployment, merge it into the full catalog file read via `NEXUS_ECONOMY_CONFIG`, including when the catalog is mounted from a Secret. In Helm, use `controlplane.env` for the Stripe variables and keep the API and webhook secrets in a Kubernetes Secret. The integration also requires distinct recurring Plus and Pro hosting Price IDs from the same Stripe mode. Configure the billing portal to allow plan changes for hosting prices and cancellation for supporter subscriptions. [Nexus dashboard deployment](web.md#configuration) · [Stripe customer portal](https://docs.stripe.com/customer-management)

   ```yaml
   economy:
     config:
       stripePrices:
         # Paste every generated product-to-Price-ID entry here.
   controlplane:
     env:
       - name: NEXUS_STRIPE_ENABLED
         value: "true"
       - name: NEXUS_STRIPE_SECRET_KEY
         valueFrom:
           secretKeyRef: {name: nexus-stripe, key: api-key}
       - name: NEXUS_STRIPE_WEBHOOK_SECRET
         valueFrom:
           secretKeyRef: {name: nexus-stripe, key: webhook-secret}
       - name: NEXUS_STRIPE_PLUS_PRICE_ID
         value: "price_REPLACE_WITH_HOSTING_PLUS"
       - name: NEXUS_STRIPE_PRO_PRICE_ID
         value: "price_REPLACE_WITH_HOSTING_PRO"
   ```

## Sandbox acceptance and live cutover

From a signed-in staging account, enter a configured creator code and open Checkout from the storefront. Buy a gem pack, a monthly supporter rank, a lifetime supporter rank, and the Season 1 cash pass. Use Stripe's `4242 4242 4242 4242` test card, a future expiration date, and any valid test CVC. Use separate players for overlapping grants to the same rank or season. Return to the shop and check that Stripe delivered a successful webhook, `/account/purchases` shows each purchase once, and the correct balance, rank or pass appears. Verify creator attribution in `/admin/revenue` or `nexusctl economy payouts`. Cancel one Checkout before paying and verify that the account received no grant. [Stripe test cards](https://docs.stripe.com/testing#cards) · [Nexus storefront](web.md#store-and-account)

Refund a gem pack in the sandbox and verify the wallet and payout adjustments. Claim a premium reward, refund the paid pass, and verify that access, its item and its coins are recovered. Use Stripe's dispute test cards for a fresh purchase and verify reversal and restoration after a test dispute win. Open an eligible sandbox subscription in Stripe and select **Run simulation**. Advance through one renewal and verify that the extra month's stipend arrives once. Simulate a failed renewal and verify that the unpaid invoice adds no gems and access expires at the end of the paid period. Settle that invoice and verify one stipend for its billing month, including on replay. Cancel the subscription and confirm that rank access ends when Stripe reports the cancellation. [Stripe dispute test cards](https://docs.stripe.com/testing#disputes) · [Stripe subscription simulations](https://docs.stripe.com/billing/testing/test-clocks/simulate-subscriptions)

For live cutover, run `nexusctl economy stripe bootstrap --secret-key-file "$STRIPE_KEY_FILE" > stripe-prices.yaml` with the live key. Create the live webhook destination and capture its signing secret. Deploy the live catalog mappings, live API key, live webhook secret and live hosting Price IDs together to the production database and dashboard. Verify TLS and a successful live webhook delivery, then check that the first legitimate order appears once in purchase history and records the expected grants. Price IDs, Customer IDs and webhook signatures are scoped to their Stripe mode. [Stripe go-live checklist](https://docs.stripe.com/get-started/checklist/go-live) · [Stripe webhook setup](https://docs.stripe.com/webhooks)

If Stripe delivers a signed payment whose terms differ from the reserved order, Nexus acknowledges it and records the exception in `economy_payment_exceptions`. Watch `nexus_economy_payment_exceptions_total` and the control-plane log entry `Stripe economy payment requires review`. Compare the expected and observed terms with the Stripe payment. Fix the Stripe configuration or refund the payment where needed. A retried event that now verifies against the order can fulfill it. [Economy reconciliation](economy.md#stripe-and-referrals)

## Pricing rationale

The owner chose to keep the existing catalog prices for launch. Monthly ranks provide an entry price and a recurring stipend. Lifetime ranks give supporters a one-time payment option. The larger gem packs give more gems per dollar, and the Season 1 pass can be unlocked with cash or the gem wallet.

| Offer | Price |
| --- | --- |
| Lantern | $3.99 per month or $34.99 lifetime |
| Beacon | $7.99 per month or $74.99 lifetime |
| 500 gems | $4.99 |
| 1,100 gems | $9.99 |
| 2,400 gems | $19.99 |
| Season 1 premium pass | $7.99 or 750 gems |

## Offline regression suite

Install [stripe-mock v0.206.0](https://github.com/stripe/stripe-mock/releases/tag/v0.206.0) and start it locally. With PostgreSQL available, point `NEXUS_TEST_POSTGRES_URL` at a disposable database where the test user can create schemas.

```sh
stripe-mock -http-port 12111
```

```sh
cd services
NEXUS_TEST_STRIPE_MOCK_URL=http://127.0.0.1:12111 \
NEXUS_TEST_POSTGRES_URL='postgres://postgres@127.0.0.1:5432/postgres?sslmode=disable' \
go test -race -mod=readonly -count=1 ./internal/billing ./internal/economy ./internal/nexusctl
```

CI runs the same suite for payment changes and on manual dispatch. It verifies a pinned, cached stripe-mock binary and uses the runner's local PostgreSQL installation. Without the mock URL the mock suite skips. Without the database URL the PostgreSQL cases skip.

The official mock validates the API routes and request parameters and supplies the hosted Checkout URL. The fixture checks the documented Basil `payment_method_types[0]=card` field locally and omits it from the request forwarded to stripe-mock v0.206.0, whose schema rejects it. The fixture layer adds Product and Price persistence and normalizes one-time Price recurrence, supplies paid invoice links and the current Subscription, PaymentIntent, Charge and Dispute records, and builds the event payloads. The fixtures sign the raw request body with Stripe's timestamped HMAC-SHA256 scheme. Nexus runs its real Connect handlers, signature and mode checks, reconciliation, ledger writes, entitlement changes and creator attribution. Hosted Checkout interaction, card processing, Stripe's event delivery and account settings require the sandbox acceptance checks above. [stripe-mock behavior](https://github.com/stripe/stripe-mock#stripe-mock) · [Stripe webhook signatures](https://docs.stripe.com/webhooks/signature)
