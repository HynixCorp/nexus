# Nexus economy

## Client contract

[EconomyService](../proto/nexus/v1/economy.proto) uses unary Connect on the control plane. The public catalog exposes fixed item contents and prices. Browser player methods derive the account UUID from the signed session. Trusted lobby and proxy callers supply an explicit UUID. Game servers read the loadout and entitlements of players on their server. Administrative changes require an admin credential and record its principal, reason and idempotency key.

Coins come from matches and reward grants. Gems come from fixed Stripe packs, supporter stipends and reward grants. A product can offer alternative currencies. A virtual purchase or gift chooses one currency and supplies a unique idempotency key for the payer. Reuse that key and the same request on retry. Checkout uses its own idempotency key and grants only after confirmed payment. Purchase history includes refunds. [Minecraft Usage Guidelines](https://www.minecraft.net/en-us/usage-guidelines)

A cosmetic product ID is its content ID in inventory and loadout. The supported slots are `kill_effect`, `death_effect`, `victory`, `projectile_trail`, `walk_trail`, `cage`, `chat_color`, `title`, `pet`, `gadget` and `emote`. Bundles expand to fixed cosmetic item IDs. Supporter tiers are granted as entitlements. Read `premium_season_ids` for battle-pass access. A display integration can use the supporter prefix after applying the network role display rules.

Listen to `nexus.economy.wallet`, `nexus.economy.loadout` and `nexus.economy.entitlement` for `EconomyPlayerChangedEvent`. Each event names the player whose authoritative state should be fetched again. Fetch on join and periodically to recover from missed notifications.

In Go, use `economy.Granter` with `Grant(context.Context, economy.GrantRequest) error`. A grant contains the player UUID, stable source, idempotency key, reason, coins, gems and cosmetic item IDs. The source namespaces keys for each caller.
