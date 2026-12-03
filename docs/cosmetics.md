# Nexus cosmetics

Players open the wardrobe with `/cosmetics` or `/wardrobe`. Choose a slot and an item to see its rarity, ownership and current equip state. Players can preview locked items. In managed lobbies, owned items can be equipped or unequipped and locked offers show the current coin and gem prices. The store action sends a clickable dashboard link. On managed game servers the wardrobe is available for browsing and previews, and players change their loadout from a lobby or the store.

Walk trails, companions, hats, gadgets and emotes are lobby cosmetics. Use an equipped gadget or emote from its wardrobe entry or with `/cosmetics gadget` and `/cosmetics emote`. Hats share the companion slot. The plugin displays vanilla item models on non-persistent Paper display entities and follows the player at a short interval. Minecraft supplies the models. [Paper display entities](https://docs.papermc.io/paper/dev/display-entities/) · [Paper item model data component](https://javadocs.papermc.io/paper/26.3/io/papermc/paper/datacomponent/DataComponentTypes.html#ITEM_MODEL)

`/cosmetics visibility` and the wardrobe's visibility button let a player hide other players' effects, displays and chat decorations across managed servers that read the player's `cosmetics.visibility` preference. In standalone play, visibility edits stay in memory for the life of the server. Personal previews go to their viewer. Projectile trails go to the shooter. Players still see the game's actual cage glass and any names shown by the server's tab-list owner.

## Game and renderer integration

Get `NexusApi.get().cosmetics()` on the Paper thread at the moment the effect should play. NexusCore's `CosmeticHooks` service resolves to vanilla fallbacks when the plugin is absent. The effects and cage style require the player's loaded snapshot to contain the equipped cosmetic in the matching slot and inventory. The game remains responsible for scoring, game physics, drops and the mechanics of its spawn cage.

| Hook | Catalog slot | Rendering |
| --- | --- | --- |
| `kill` | `kill_effect` | Burst at the elimination location, raised for a final kill |
| `death` | `death_effect` | Burst at the victim's location |
| `victory` | `victory` | An initial effect and additional frames during the supplied duration |
| `projectile` | `projectile_trail` | Trail while the projectile is valid and in flight |
| `objective` | `kill_effect` | Burst at the objective with height adjusted for bed, goal and wool |
| `cageBlock` | `cage` | Fresh vanilla glass block data, standard or stained |

The chat integration wraps Paper's installed renderer after NexusCore's `RoleDisplay`. A cosmetic badge follows the name. The renderer keeps the authoritative staff prefix and any explicit name and message colours. Standalone servers decorate tab-list names while they hold the plain name or the plugin's own previous value. A plugin with a Paper classpath dependency on NexusCosmetics can resolve `us.jcedeno.nexus.cosmetics.CosmeticIdentity` through Bukkit's ServicesManager. Its thread-safe `name` and `message` methods take the subject UUID, viewer and raw Adventure component. Apply the name decoration before composing the authoritative prefix. [NexusCore role display](../platform/paper-core/README.md#network-roles)

## Catalog and economy

The shipped [visual catalog](../features/cosmetics/src/main/resources/catalog.yml) contains 66 fixed cosmetics. The [default economy products](../features/cosmetics/src/main/resources/economy-products.json) list every item with the exact stable product ID, slot, name, rarity and default price in protobuf JSON. The economy seeds use those IDs directly as inventory and loadout IDs. Update both resources together for new default products. Rarity affects presentation. [Economy service](economy.md)

| Slot | Product IDs |
| --- | --- |
| `kill_effect` | `ember-burst`, `petal-pop`, `critical-spark`, `soul-bloom`, `spellbreak`, `starlight` |
| `death_effect` | `snowfall`, `last-leaf`, `spore-release`, `ghost-light`, `fading-magic`, `last-fireflies` |
| `victory` | `firework-sparks`, `heartfelt-win`, `victory-lap`, `glowing-champion`, `aurora-crown`, `supernova` |
| `projectile_trail` | `flint-flicker`, `frost-shot`, `petal-arrow`, `enchanters-arc`, `electric-arc`, `comet-tail` |
| `walk_trail` | `petal-steps`, `snow-prints`, `garden-path`, `copper-embers`, `witch-walk`, `firefly-path` |
| `cage` | `sea-glass`, `honey-glass`, `rose-glass`, `forest-glass`, `amethyst-glass`, `sapphire-glass` |
| `chat_color` | `mint-chat`, `sky-chat`, `peach-chat`, `lilac-chat`, `sunrise-chat`, `rose-chat` |
| `title` | `explorer-badge`, `wanderer-badge`, `stargazer-badge`, `duelist-badge`, `trailblazer-badge`, `luminary-badge` |
| `pet` | `lantern-sprite`, `bloom-buddy`, `amethyst-wisp`, `copper-top-hat`, `pumpkin-cap`, `sea-crown` |
| `gadget` | `pocket-snow`, `pocket-garden`, `petal-fan`, `sparkler`, `prism-projector`, `stargazer` |
| `emote` | `heart-you`, `good-game`, `music-note`, `cheers`, `well-played`, `star-struck` |

In standalone mode, all catalog items are available and equips last for the lifetime of the plugin. On managed Paper, the economy Java client reads `GetInventory`, `GetLoadout`, and `GetEntitlements` asynchronously at join and on a staggered refresh interval. NATS `nexus.economy.loadout` and `nexus.economy.entitlement` invalidate the affected online player's cache. A failed ownership read leaves the affected player with vanilla visuals until refresh succeeds. Managed game credentials require the player's current server presence. The chart's `auth.gameServerReads` provides that credential to games. External NATS deployments need both subjects in the relevant workload subscription permissions.

The wardrobe refreshes offers from `ListCatalog`. Set the HTTPS dashboard origin through `cosmetics.store-base-url` in the ServerTemplate's `spec.defaultSettings`, `NEXUS_STORE_BASE_URL` when launching Paper directly, or `store-base-url` in `plugins/NexusCosmetics/config.yml`, in that order. The wardrobe opens `/store/product/<product-id>` on that origin for listed offers.

## Performance

Plugin settings live in `plugins/NexusCosmetics/config.yml`. The default minimum TPS is 17.5, using Paper's one-minute TPS and average tick time. Under the threshold, the visual queue stops emitting and active displays are removed. Victory deadlines continue to expire. The default view range is 32 blocks, further limited by the viewer's client distance and visibility. Privacy settings apply before shared particles and display visibility are sent.

The default per-tick limits are 36 particles each per source and viewer, 240 particle deliveries total, and three display spawns with one spawn per owner. At most two displays per owner and 24 displays overall may be active. Up to 96 projectile trails can be tracked at once, with eight per shooter. Every particle delivery counts against the tick budget. Lobby movement and display updates are staggered across ticks.

## Verification

```sh
./gradlew :features:cosmetics:build
./gradlew :platform:paper-core:shadowJar :games:fightclub:shadowJar :features:cosmetics:shadowJar
python3 features/cosmetics/e2e/fightclub.py
```

The bot fixture uses Paper 26.3 build 273 and the existing FightClub harness. It equips both players via the wardrobe, expects the configured kill and repeated victory particle packets, verifies melee damage and a champion, and checks the two-player match result and clean server recycle. Logs and the JSON report are under `tools/bots/build/reports/e2e/cosmetics-fightclub/`. [Bot test environment](testing-e2e.md)

## Promotion candidates

- Paper-core should expose a player identity decoration service in its own namespace and consume it from `RoleDisplay` for managed tab lists. The current role renderer independently owns the tab name and assembles staff prefixes. Compose the cosmetic name before the prefix and keep the existing team-name ownership check.
- A network-owned cosmetics privacy preference would let players carry their setting across ephemeral backends.
