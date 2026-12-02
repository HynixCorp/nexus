# Player preferences and Paper identity

## Preferences

[PreferencesService](../proto/nexus/v1/preferences.proto) stores settings in the control plane so they survive server replacement. PostgreSQL applies the schema under `goose_preferences_version`. In a development control plane with the memory store, restarting clears preferences.

| Operation | Contract |
| --- | --- |
| `ListPreferences` | Returns the namespace's documents in slot order and the number of currently writable slots. A fresh namespace returns an empty list. |
| `PutPreference` | Creates with expected version `0`. Updates require the document's last observed version. Returns the saved document with a new revision. |
| `DeletePreference` | Requires the last observed version. Removing the final slot frees the namespace. |
| `ListPreferenceNamespaces` | Lists the signed-in web player's namespaces and their latest document revisions. |
| `ClearPreferenceNamespace` | Clears every slot in one namespace for the signed-in web player. Requires the revision from the list. |

New players can store up to 64 namespaces. There are 56 general slots with at most 16 per game prefix, seven slots for `ui.*` including one reserved for `ui.locale`, and one for `cosmetics.visibility`. Older namespaces remain readable, writable and removable. Existing namespaces above a game's cap do not take slots from other games. The account wallet page lists saved preferences and lets the player clear a namespace after confirming. Names are lowercase dotted identifiers up to 80 characters. Documents contain up to 16 KiB of application-owned bytes. Slot `0` is available to everyone. `bridge.hotbar` and `duels.kit.<kit>` use the active economy entitlement's `extra_saved_kit_layouts`, with a ceiling of 32 writable slots per namespace. When an entitlement expires, the extra documents remain readable and can be deleted. Games can use `writable_slots` to decide which layouts can be selected or edited.

A version conflict returns `aborted`. Read the latest value before resolving the conflict. A timeout can also leave a write's outcome uncertain. A limit returns `resource_exhausted`, and an invalid slot, name, document size or version returns `invalid_argument`. Revisions are opaque and a recreated document receives a new revision.

### Access

- Web sessions use the same-origin cookie. Omit `player_uuid` to select the account from the session.
- An issued Lobby token can access a player's namespace while the proxy reports that player on the lobby. With `auth.gameServerReads`, issued Minigame and CustomGame tokens can access player namespaces that begin with their exact game ID followed by a dot, such as `kitpvp.kit.classic`. They can also access `cosmetics.visibility`. The control plane verifies the MinecraftServer incarnation, token generation and the player's current proxy location.
- Build Battle uses `server_group = true`, `namespace = buildbattle.recent-themes` and an empty player UUID. Official servers share history by fleet, falling back to their template when there is no fleet. Custom games share history by owner and template. This scope has one slot and is available only to the corresponding Build Battle workload.
- Shared `ui.*` namespaces are enabled individually. `ui.locale` stores the player's language across games and the lobby in slot 0, as a UTF-8 locale code such as `en_US`. The player's own web session and eligible workloads can read and write it under the same presence and credential rules as `cosmetics.visibility`.
- The agent relay signs managed Paper calls with the current credential. The API uses the same `auth.gameServerReads` flag as game role and entitlement reads. [Workload tokens](deployment.md#workload-tokens)

### Java adoption

[PreferencesClient](../platform/client/src/main/java/us/jcedeno/nexus/client/preferences/PreferencesClient.java) provides asynchronous `list`, `put` and `delete`. Select a scope with `player(UUID, namespace)` or `buildBattleHistory()`.

Register a player namespace from a plugin that declares its NexusCore dependency. Resolve `PaperPreferences` from Bukkit's ServicesManager. The service is available on managed Paper servers with an endpoint and workload credential. Keep the game's default if the preference has no saved value. Use the game's standalone storage when the service is unavailable.

```java
PaperPreferences preferences = getServer().getServicesManager().load(PaperPreferences.class);
if (preferences != null) {
    watch = preferences.watch(this, "bridge.hotbar",
        (player, state) -> applySavedLayout(player, state.getDocumentsList()),
        (player, failure) -> showLayoutUnavailable(player));
}
```

Callbacks run on the server thread. Validate and decode bytes in the adopter before applying them. `Watch.snapshot(player)` is empty until a read completes. After loading, call `Watch.save(player, slot, bytes)` and handle its returned future when reporting a save. Saves to one slot in a debounce window use the latest bytes. RPCs run asynchronously and write with the last acknowledged version. A failed write completes its receipt exceptionally and reloads authoritative state. Set `preferences.debounce-ticks` in NexusCore's config to change the default 10-tick window.

`Watch.flush(player)` dispatches pending saves and completes after their receipts arrive. Start it before initiating a transfer if the destination needs the new value. Quit dispatches pending writes on a best-effort basis because the proxy can already have moved the player's location. Keep the game defaults during an initial read and use a separate loading state if the player opens the editor before it completes.

Build Battle should use the client directly for its group scope. After a version conflict, read the group document and merge the newly played theme into the bounded history before retrying.

| Scope | Files that adopt it |
| --- | --- |
| `bridge.hotbar` | `/bridge layout` shows the active save slot. In the lobby, use `/bridge layout slot <number>` to choose a writable layout for the current connection. `/bridge layout set <digits>` and `/bridge layout reset` save to the selected slot. Bridge validates each layout and falls back to slot 1 if the selected slot becomes unavailable. |
| `duels.kit.<kit>` | `games/duels/src/main/java/us/jcedeno/nexus/duels/HotbarLayouts.java` adds the preference-backed implementation, and `DuelsPlugin.java` injects it. `LayoutEditor.java` can report async save results and show the writable slots. |
| `kitpvp.kit.<kit>` | `/kitpvp layout <kit> <order>` saves one hotbar permutation in slot 0. `reset` restores the default order. KitPvP applies the saved layout the next time the kit is equipped. |
| `bedwars.quickbuy` | `games/bedwars/src/main/java/us/jcedeno/nexus/bedwars/BedWarsShops.java` loads and writes the ordered offer IDs. `BedWarsMatch.java` owns the shop instance and can bind the watch to its lifecycle. |
| `buildbattle.recent-themes` | `games/buildbattle/src/main/java/us/jcedeno/nexus/buildbattle/ThemeHistory.java` implements the group read and merge, and `BuildMatch.java` supplies the result to the theme deck when the async read completes. |
| `cosmetics.visibility` | `features/cosmetics/src/main/java/us/jcedeno/nexus/cosmetics/CosmeticsPlugin.java` moves the hide-others flag from player data to the watch and keeps the standalone fallback. |

## Identity

NexusCore composes the highest role, supporter prefix, name and guild tag. Set `identity.order` to reorder or omit components. Keep `name` in the list. `identity.chat`, `identity.tab-list` and `identity.name-tags` control each surface. The role display switches and existing `roles.display-name` language override still apply. The guild tag wrapper lives at `identity.guild-tag` in the core language bundle.

Chat passes the composed component through the game's renderer. Cosmetic titles appear on hover in chat. Game-owned tab names and scoreboard teams keep their formatting and team colours. NexusCore creates individual scoreboard teams only for entries without a game team. Shared displays apply a cosmetic style only when visible to every viewer. Plugins supply cosmetic style through Bukkit's `IdentityCosmetics` service.

Roles retain their existing `nexus.player.roles` refresh. Supporter prefixes refresh on `nexus.economy.entitlement`. NexusCosmetics refreshes its provider cache on `nexus.economy.loadout` and entitlement changes. Guild updates publish a display invalidation on `nexus.social.guild-tags`. External NATS deployments should grant Paper subscription access to that subject. The guild RPC checks workload presence on each requested UUID. NexusCore reconciles rank and guild data on join and every `identity.refresh-seconds` (default 60) to recover from missed NATS events.

## Dashboard reads

A verified session with the current stored `owner` or `admin` role can read creator payouts, another player's purchase history by UUID and growth revenue analytics. Balance adjustments, grants and revocations require an operator credential. A player without an admin role can read their own purchase history.

`GetGuildLeaderboard` and `GetBattlePass` accept signed-out requests. A public guild entry includes the guild ID, name, tag, level, XP and rank. The public battle-pass response includes the season and the free and premium tier rewards. XP, unlock status and claim history are available through authenticated player progress. Each public route allows 60 browser reads per client and 1,200 total per replica per minute. Web auth resolves client addresses through the configured trusted proxy hops. [Trusted proxies](web.md#trusted-proxies)
