# Nexus economy

## Client contract

[EconomyService](../proto/nexus/v1/economy.proto) uses unary Connect on the control plane. The public catalog exposes fixed item contents and prices. Browser player methods derive the account UUID from the signed session. Trusted lobby and proxy callers supply an explicit UUID. Game servers read the loadout and entitlements of players on their server. Administrative changes require an admin credential and record its principal, reason and idempotency key.

Coins come from matches and reward grants. Gems come from fixed Stripe packs, supporter stipends and reward grants. A product can offer alternative currencies. A virtual purchase or gift chooses one currency and supplies a unique idempotency key for the payer. Reuse that key and the same request on retry. Checkout uses its own idempotency key and grants only after confirmed payment. Purchase history includes refunds. [Minecraft Usage Guidelines](https://www.minecraft.net/en-us/usage-guidelines)

A cosmetic product ID is its content ID in inventory and loadout. The supported slots are `kill_effect`, `death_effect`, `victory`, `projectile_trail`, `walk_trail`, `cage`, `chat_color`, `title`, `pet`, `gadget` and `emote`. Bundles expand to fixed cosmetic item IDs. Supporter tiers are granted as entitlements. Read `premium_season_ids` for battle-pass access. A display integration can use the supporter prefix after applying the network role display rules.

Listen to `nexus.economy.wallet`, `nexus.economy.loadout` and `nexus.economy.entitlement` for `EconomyPlayerChangedEvent`. Each event names the player whose authoritative state should be fetched again. Fetch on join and periodically to recover from missed notifications.

In Go, use `economy.Granter` with `Grant(context.Context, economy.GrantRequest) error`. A grant contains the player UUID, stable source, idempotency key, reason, coins, gems and cosmetic item IDs. The source namespaces keys for each caller.

## Deployment and pricing

The control plane loads the bundled catalog by default. The Helm chart renders an economy ConfigMap from [the defaults](../deploy/helm/nexus/economy/default.yaml) and `economy.config` overrides. Outside Kubernetes, set `NEXUS_ECONOMY_CONFIG` to a YAML file. The control plane validates products, supporter tiers, referral rates and price bindings at startup. A product list override replaces the list. Keep cosmetic IDs in sync with the [cosmetics catalog](../features/cosmetics/src/main/resources/economy-products.json). A purchase can supply `expected_product` to bind its debit to the catalog entry the buyer confirmed.

The chart enables `auth.gameServerReads` by default. Minigame and CustomGame pods receive a renewable server token through the pod agent's loopback relay. The token can read wallet balances, inventory, loadouts, entitlements, roles and supported progression summaries for players whose current proxy location names that server. Lobbies perform purchases and wardrobe changes. Staff roles keep their existing grants and display precedence. `auth.paperModeration` independently enables the existing moderation RPCs and events.

The economy reward consumer uses the shared match result stream and credits a configured participation reward plus a win bonus. It deduplicates by server and result ID, counts each participant once and uses the result timestamp's UTC day for the account-wide daily cap. Match rewards have a configurable minimum duration. Virtual purchases, gifts and reward grants commit their wallet changes, ownership and invalidation events together. A gift accepts a recipient's Minecraft UUID and charges the giver.

The catalog includes Lantern and Beacon monthly and lifetime supporter ranks, the `season-1` premium pass and three fixed gem packs. Tier perks are available through `GetEntitlements`. Beacon gives the party queue priority in casual and ranked play. Lantern adds one CustomGame slot to the hosting plan and Beacon adds two. The control plane uses the active tier for both rules. [Queue order and hosting limits](controlplane.md)

Lifetime ranks grant stipends on UTC calendar months. A paid renewal can grant the month's stipend at the tier's rate. When tiers overlap the wallet receives at most the largest eligible stipend for that month.

### Stripe and referrals

Configure the existing Stripe integration with a dashboard origin and PostgreSQL. Add each cash product's Stripe Price ID under `economy.config.stripePrices`. The amount and currency must match the catalog. Monthly products require a monthly recurring Price. Checkout verifies these terms and keeps product, amount and referral data with the order. For subscription management use the existing Stripe billing portal. [Hosting and billing configuration](web.md)

On the existing `/webhooks/stripe` endpoint, enable Checkout completion and asynchronous payment success, the subscription lifecycle events, `invoice.paid`, `invoice.payment_succeeded`, `charge.refunded`, dispute create/update/close and refund create/update. Keep the provider endpoint on the configured Stripe account. The reconciliation path uses the Basil API's invoice payment links. Configure supporter Prices with a single card payment per invoice and no coupons or prorations. [Stripe invoice payments API](https://docs.stripe.com/api/invoice-payment/list?api-version=2025-04-30.basil)

Set creator entries under `economy.config.creators`, keyed by referral code. Each entry contains the creator's Minecraft `playerUuid` and the commission in `basisPoints` (1,000 means 10%). Players select a code before checkout. The code is snapshotted on checkout and copied to Stripe metadata. The payout report groups by code and currency. It records sales and refund or dispute adjustments in the period when Nexus reconciled them. Currency values use minor units.

A full refund or active chargeback reverses the linked rank or pass. Partial gem refunds claw back the corresponding portion of the pack. When the player has spent those gems, the journal records the outstanding amount for review and subsequent gem credits repay it before becoming spendable. Review entries in `economy_journal` and current outstanding amounts in `economy_accounts.state->>'GemDebt'`. `economy_postings` exposes the equal and opposite player and treasury entries. Players can read the state of their purchases through `ListEconomyPurchases`.

### Administration

Use a short-lived admin token in `NEXUS_TOKEN`. Supply a unique key for each audited change and reuse it on retry.

```sh
nexusctl economy adjust -key ops-123 -reason "restore interrupted reward" -currency coins -delta 150 "$PLAYER_UUID"
nexusctl economy grant -key ops-124 -reason "community contest" "$PLAYER_UUID" ember-burst
nexusctl economy revoke -key ops-125 -reason "duplicate manual award" "$PLAYER_UUID" ember-burst
nexusctl economy payouts -from 2026-12-01 -until 2027-01-01
```
