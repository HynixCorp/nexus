# Nexus economy

## Client contract

[EconomyService](../proto/nexus/v1/economy.proto) uses unary Connect on the control plane. The public catalog exposes fixed contents and prices for available items. Browser player methods derive the account UUID from the signed session. Proxy and lobby callers supply an explicit UUID. An issued lobby token can act for a player only while the proxy reports that player on the lobby. A gift checks the giver’s location and may be sent to a player elsewhere. Administrative changes require an admin credential and record its principal, reason and idempotency key.

Coins come from matches and reward grants. Gems come from fixed Stripe packs, supporter stipends and reward grants. A product can offer alternative currencies. A virtual purchase or gift chooses one currency and supplies a unique idempotency key for the payer. Reuse that key and the same request on retry. Checkout uses its own idempotency key and grants only after confirmed payment. Purchase history includes refunds. [Minecraft Usage Guidelines](https://www.minecraft.net/en-us/usage-guidelines)

A cosmetic product ID is its content ID in inventory and loadout. The supported slots are `kill_effect`, `death_effect`, `victory`, `projectile_trail`, `walk_trail`, `cage`, `chat_color`, `title`, `pet`, `gadget` and `emote`. Bundles expand to fixed cosmetic item IDs. Supporter tiers are granted as entitlements. Read `premium_season_ids` for battle-pass access. A display integration can use the supporter prefix after applying the network role display rules.

Listen to `nexus.economy.wallet`, `nexus.economy.loadout` and `nexus.economy.entitlement` for `EconomyPlayerChangedEvent`. Each event names the player whose authoritative state should be fetched again. Fetch on join and periodically to recover from missed notifications.

In Go, use `economy.Granter` with `Grant(context.Context, economy.GrantRequest) error`. A grant contains the player UUID, stable source, idempotency key, reason, coins, gems and cosmetic item IDs. The source namespaces keys for each caller.

## Deployment and pricing

The control plane loads the bundled catalog by default. The Helm chart renders an economy ConfigMap from [the defaults](../deploy/helm/nexus/economy/default.yaml) and `economy.config` overrides. Outside Kubernetes, set `NEXUS_ECONOMY_CONFIG` to a YAML file. The control plane validates products, supporter tiers, referral rates and price bindings at startup. A product list override replaces the list. Keep cosmetic IDs in sync with the [cosmetics catalog](../features/cosmetics/src/main/resources/economy-products.json). Purchases and gifts can supply `expected_product` to bind the debit to the catalog entry the buyer confirmed. A stale quote is refused before any debit or grant.

The chart enables `auth.gameServerReads` by default. The flag authorizes Minigame, CustomGame and declaratively managed official realm tokens to read wallet balances, inventory, loadouts, entitlements, roles and supported progression summaries for players whose current proxy location names that server. Player-owned Persistent worlds have no economy read scope. Lobbies perform purchases and wardrobe changes. `auth.moderation.officialServers` enables moderation RPCs and events for official workloads independently of game reads.

The economy reward consumer uses the control-plane-signed match result stream and credits a configured participation reward plus a win bonus. It deduplicates by server and result ID, counts each participant once and uses the UTC day of processing for the account-wide daily cap. The economy consumer refuses results more than eight days old, and the leader's maintenance worker sweeps claim IDs older than nine days each hour. Match rewards have a configurable minimum duration above the network qualification floor. Host-created games and persistent worlds pay no match rewards by default. Virtual purchases, gifts and reward grants commit their wallet changes, ownership and invalidation events together. A gift accepts a recipient's Minecraft UUID and charges the giver.

The catalog includes Lantern and Beacon monthly and lifetime supporter ranks, the `season-1` premium pass and three fixed gem packs. Tier perks are available through `GetEntitlements`. Beacon gives the party queue priority in casual and ranked play. Lantern adds one CustomGame slot to the hosting plan and Beacon adds two. The control plane uses the active tier for both rules. [Queue order and hosting limits](controlplane.md)

Lifetime ranks grant stipends on UTC calendar months. A paid renewal can grant the month's stipend at the tier's rate. When tiers overlap the wallet receives at most the largest eligible stipend for that month.

### Stripe and referrals

Configure the existing Stripe integration with a dashboard origin and PostgreSQL. Use `nexusctl economy stripe bootstrap` to provision the catalog's cash Products and Prices, then paste the generated mapping under `economy.config.stripePrices`. The amount and currency must match the catalog. Monthly products require a monthly recurring Price. Economy Checkout disables automatic tax and Adaptive Pricing and saves the verified product, price, amount and referral data with the order. In Stripe’s billing portal, allow plan switches only between the hosting products and prices. Supporter subscriptions can use the portal’s cancellation and payment-method management. [Payments runbook](payments.md) · [Stripe portal configuration](https://docs.stripe.com/api/customer_portal/configurations/create?api-version=2025-04-30.basil)

On the existing `/webhooks/stripe` endpoint, enable Checkout completion and asynchronous payment success, the subscription lifecycle events, `invoice.paid`, `invoice.payment_succeeded`, `charge.refunded`, dispute create/update/close and refund create/update/failure. Keep the provider endpoint on the configured Stripe account. The reconciliation path uses the Basil API's invoice payment links. Configure supporter Prices with a single card payment per invoice and no coupons or prorations. [Stripe invoice payments API](https://docs.stripe.com/api/invoice-payment/list?api-version=2025-04-30.basil)

Set creator entries under `economy.config.creators`, keyed by referral code. Each entry contains the creator's Minecraft `playerUuid` and the commission in `basisPoints` (1,000 means 10%). Players select a code before checkout. The code is snapshotted on checkout and copied to Stripe metadata. The payout report groups by code and currency. It records sales and refund or dispute adjustments in the period when Nexus reconciled them. Currency values use minor units.

Stripe payments must match the reserved amount, currency, product, price and billing cadence. Nexus holds a verified mismatch for operator review and acknowledges the webhook with HTTP 204. The mismatched payment grants no items, currencies, access or creator commission. Independently verified payments keep their grants. A subsequent delivery that verifies against the original order can fulfill it. The exception stays available under `economy_payment_exceptions` with expected and observed terms, a reason, and first and last seen timestamps. The control plane logs `Stripe economy payment requires review` and increments `nexus_economy_payment_exceptions_total` on the first exception for a payment. Use Stripe to correct or refund payments that remain mismatched.

### Refunds and chargebacks

A full refund or active chargeback reverses the linked rank or pass. A partial gem-pack refund reverses a proportionate share of the pack, rounded down to whole gems. Any active or lost chargeback reverses the full pack.

Gems share one balance. For a gem-pack reversal, Nexus first recovers from gem-funded lifetime ranks bought since the payment, newest first, so those ranks’ stipends cannot cover a refund while the rank stays active. Nexus then uses available gems, recovers the remaining amount from other gem purchases or gifts since the payment, newest first, and records any shortfall as gem debt. A purchase is suspended in full while any portion of its price offsets a reversal. A whole gift is suspended on the recipient’s account, its loss is journaled there, and an item whose last grant was revoked is unequipped. Independent item grants continue to provide ownership. Losing a lifetime rank also recovers the stipends it generated, including from later gem purchases and gifts when needed.

When a player loses their last active premium pass for a season, Nexus suspends claimed premium rewards for that season. It removes the source of the claimed items, claws back coins into debt when necessary, and applies the same wallet and purchase recovery to premium gems. Free rewards remain usable. A delayed premium claim is held while the player lacks premium access. A valid new pass or a successful dispute restores the corresponding claims. A dispute won also releases the purchase suspensions and restores the wallet amounts from that reversal. Players may re-equip restored items.

Outstanding debt blocks purchases and gifts in that currency. Future credits repay debt before increasing the spendable balance. During gem debt, gem-funded lifetime stipends cannot be issued or used for repayment. The rule applies to new reversals of purchases made before this policy as well. Previously settled reversals retain their historical accounting.

Review journal entries in `economy_journal` and outstanding amounts in `economy_accounts.state->>'GemDebt'` and `economy_accounts.state->>'CoinDebt'`. `economy_postings` exposes equal and opposite player and treasury entries. Players can check their purchase status through `ListEconomyPurchases`.

### Administration

Use a short-lived admin token in `NEXUS_TOKEN`. Supply a unique key for each audited change and reuse it on retry.

```sh
nexusctl economy adjust -key ops-123 -reason "restore interrupted reward" -currency coins -delta 150 "$PLAYER_UUID"
nexusctl economy grant -key ops-124 -reason "community contest" "$PLAYER_UUID" ember-burst
nexusctl economy revoke -key ops-125 -reason "duplicate manual award" "$PLAYER_UUID" ember-burst
nexusctl economy payouts -from 2026-12-01 -until 2027-01-01
```
