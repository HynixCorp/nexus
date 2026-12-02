# Nexus lobby

The Paper lobby brings together official games, hosted worlds, the store, progression and social features.
The hotbar opens the game selector, community browser, My Servers, Create Server, profile, lobby selector,
social hub and wardrobe. The wardrobe slot becomes a leave-queue item while queued. The last slot toggles
player visibility and remembers the setting on the network.

## Run locally

Requires Java 25. Gradle starts Paper 26.3 with both NexusCore and NexusLobby.

```sh
./gradlew :lobby:build --console=plain
./gradlew :lobby:runServer --console=plain
```

Join `localhost:25565` from a Minecraft 26.3 client. The standalone backend keeps templates, server
state and matchmaking tickets in memory. To exercise the lifecycle, open **Server Browser** and join
**Mossy Hollow**, or create a private **UHC** with scenarios and a team size. The fixture becomes
ready after a short delay, and chat shows the intended transfer target. Newly created servers appear
under **My Servers**. Standalone queues accept and cancel tickets. The demo catalog, wallet, quests,
battle pass and daily reward run in memory. Open **Profile & Stats** for the progression and storefront
screens. Managed data and actual queue assignments come from the network services.

## Player screens

| Screen | What players can do |
| --- | --- |
| Game Selector | See live counts and available ranked and casual modes for 12 games. Party leaders queue the roster together. Spectate or host from the same screen. |
| Server Browser | Browse public worlds and custom games by player count, creation date or name. Filter by game, search names or join a public or unlisted server by invite ID. |
| Create Server | Choose a template and enter a name, visibility, region and the options supplied by the template. Watch startup and join when ready. |
| My Servers | See your role (owner, admin or member), join, and copy an address or share an invite ID. Owners can manage membership, promote or demote existing members on persistent worlds, edit template settings and manage domains or deletion. Owners and admins see lifecycle, visibility and MOTD actions. A server paused by the plan limit carries a **PAUSED** badge. |
| Profile & Stats | View your level, ranked divisions, lifetime and seasonal game stats, rankings, hosting plan and parkour best. |
| Store | Browse supporter ranks, gem packs, cosmetics by slot, fixed bundles and premium battle passes. Compare supporter perks, confirm a coin or gem offer, or open web checkout. |
| Quest Board and Battle Pass | View daily and weekly quests, claim completed quests, and claim earned tiers on the free and premium tracks. |
| Daily Rewards | Claim the UTC daily reward, see the streak calendar, and open configured vote sites. |
| Social | See online friends and join eligible sessions, invite and warp a party, and view guild members and toggle guild chat. |
| Lobby Selector and Wardrobe | Switch lobby instances or open the NexusCosmetics wardrobe. |

Closing the progress menu leaves its automatic transfer active. Use **Cancel transfer** or
`/lobby cancel` to stay in the lobby. Use the leave-queue item or `/lobby leavequeue` to cancel a ticket. Commands also open `/lobby store`,
`/lobby profile`, `/lobby daily`, `/lobby social` and `/lobby wardrobe`. The parkour NPC and
`/lobby parkour` start the course. Land on each checkpoint in sequence, use `/lobby parkour leave` to
leave, and check the profile for your best time. A fall returns you to your last checkpoint while the
timer keeps running. Double jump and launch pads are suspended during a timed run.

## Paused servers

After a plan downgrade the control plane keeps the servers the plan no longer covers, hibernates them and
tags them `over-quota` ([plan changes](controlplane.md#plan-changes)). The lobby reads that tag.

- In **My Servers** and **Server Browser** a paused server shows a **PAUSED** badge after its name and a
  barrier icon. Its owner reads "Paused: over your plan's limit — upgrade or free a slot" in place of the
  sleeping status. Everyone else reads that the owner's plan is the limit. The raw tag is left out of the
  tag line. Override the icon with `icons.server-paused` in `menus.yml`.
- Joining or starting a paused server still asks the control plane, because an upgrade or a freed slot
  clears the pause on the next start. When `StartServer` answers `failed_precondition` for the plan, the
  owner gets a message with a clickable link to `plans.upgrade-url`, or a pointer to **Profile & Stats →
  Hosting plans** when no link is configured. Other players are told to ask the owner.
- The manage screen of a paused server adds a tile that repeats this explanation. Nothing is deleted
  while a server is paused.

## Custom domains

**My Servers → Custom domains** reads the server again and lists its verified custom domains, then every
reserved hostname that does not route yet from `Server.pending_domains`, states the claim rules and opens
the hostname prompt. Directory updates never carry pending claims, so the screen always fetches them.

| Tile | Meaning and click |
| --- | --- |
| ✔ verified | Routes to the server. Click for a copyable address. |
| ⌛ awaiting DNS | Unverified claim with the hours left on its lease. Click to print the DNS records again. |
| ⚑ challenging another server | Another server holds the hostname. Shows the lease; click for the records that prove this claim. |
| ⏸ paused by plan | Verified but beyond the plan's custom-domain limit. It routes again after an upgrade. |

Submitting a hostname calls `AddCustomDomain` and prints the TXT and CNAME records as copyable chat lines,
then the remaining lease from `lease_expires_at`. The challenge notice appears only when the reply's
`challenge` flag is set. A reply without a lease is a verified hostname: it is reported as verified when it
routes and as paused by the plan otherwise. `domains.lease-hours` (72, matching the control plane) only
feeds the rules tile ([leases](controlplane.md#custom-domain-leases)).

## Sign in to the web dashboard

Run `/link` in the lobby to get a private six-character code. Click the code in chat to copy it, then
click **Open dashboard sign-in** and enter it on the website. The action bar shows the expiry countdown.
Another code can be requested after the current one expires. The command requires a managed lobby
with the dashboard's AuthService enabled on the control plane.

## Configure the lobby

Edit the files under `plugins/NexusLobby/` and run `/lobby reload`. The shipped resources are under
`lobby/src/main/resources/`.

- `config.yml` controls the spawn, protection movement settings, launch pads, display positions, transfer
  timeout, refresh intervals, region choices, and plan details. Set `play-domain` to your network's
  wildcard domain and `plans.upgrade-url` to the dashboard's HTTPS plans page (usually `/plans`). The
  link appears under Hosting plans and when a paused server cannot start. Set `link.dashboard-url` to the
  dashboard's HTTPS sign-in page (usually `/login`) and use `link.cooldown-seconds` to adjust the
  local cooldown after a failed request. Set `store.web-origin` to the dashboard's HTTPS origin.
- `menus.yml` controls hotbar items and slots, game names and modes, icon overrides, and sounds.
  Use `icons.<item-id>` and `slots.<screen-id>.<item-id>` to override a tile. Set `featured`,
  `new`, `mutator` and `ranked-modes` on game entries. Managed queue availability comes from
  `GetQueues`. Set a game's `enabled` to `false` to omit it when retaining the shipped defaults
  during an upgrade.
- `lang/en_US.yml` contains the MiniMessage copy. Place language overrides in the plugin data folder's
  `lang/` directory. When adding a translation, keep placeholders such as `<player>` and `<phase>`.

With `nexus.lobby.admin`, use `/lobby setspawn` at the desired arrival point, `/lobby npc add <game> [id]`
at a game selector position, and `/lobby npc remove <id>` to remove a selector. The lobby uses
Mannequins by default. Set `entity: armor-stand` on an NPC entry to use an ArmorStand. NPCs and
leaderboards are spawned as their chunks load. NPC entries with `feature` open `store`, `rewards`,
`wardrobe` or `parkour`. Under each `leaderboards` entry, set one game and period or add a
`rotation` of games and periods. The rotation advances every `refresh.leaderboard-rotation-seconds`.
Each location has one shared display. For a course board, use `game: parkour`, `stat: best_time_ms`,
and set `mode` to the course's `parkour.id`. Creative players with `nexus.lobby.build` can edit the lobby.

Set `season.active` to a key in `season.themes` and reload the lobby to apply its accent and
non-colliding block displays. To replace the parkour course, configure `parkour.points` and use a
new `parkour.id`. An ordered list of checkpoint sections sits between the start and finish. The
example course generates simple platforms in open space when a player starts. Set
`parkour.generate-platforms: false` when the map provides its own platforms.

Place a launch-pad block in the lobby and add a matching entry under `launch-pads`. For example:

```yaml
launch-pads:
  east:
    world: world
    x: 12.5
    y: 65
    z: 20.5
    yaw: -90
    block: LIGHT_WEIGHTED_PRESSURE_PLATE
    radius: 0.8
    horizontal: 2
    vertical: 0.9
```

## Network integration

Lobby servers need NexusCore, the lobby-scoped control-plane connection and NATS configured by the
platform. The browser uses the control plane for access policy and opaque page cursors. JetStream KV
and lifecycle events refresh player counts, phases and startup progress. For live transfers, enable
`bungee-plugin-message-channel` in Velocity and use the same server IDs in the proxy registry.

Selecting a sleeping server in **Server Browser** requests `StartServer` as the connected player.
Guests can wake public and unlisted servers when wake-on-join is enabled. For an unlisted server,
share its ID from **My Servers** and enter it under **Server Browser → Join by invite ID**. The
control plane enforces access and guest wake limits. The lobby waits for `READY` before transferring.

When a deployment permits delegated visibility, MOTD and sleep changes only with a world-scoped
credential, admins can open `/server` inside the world to perform those actions.

The lobby's `/link` client uses the existing `NEXUS_CONTROLPLANE_URL` and `NEXUS_TOKEN` environment
variables and the `AuthService.CreateLinkCode` RPC. The dashboard redeems codes separately.

For settings updates, the control-plane contract treats an empty value as resetting a key. Clearing
a multi-select with a nonempty template default restores that default on templates configured that way.

The `/link` client is `platform/client`'s `LinkCodeClient`, and plan-pause badges and refused-wake
messages use NexusCore's `PlanPause`, which the survival `/server` menu shares.

## Storefront, progression, social and preferences

- Economy, progression, social and growth operations use the asynchronous Java clients. The lobby
  caches reads and uses the existing relay-aware lobby credential. Wallet and supporter entitlements
  refresh after purchases and claims, on join, periodically and when NATS publishes invalidation.
- Virtual currency confirmations include the catalog product and currency. EconomyService checks
  that exact offer when debiting the wallet. An uncertain result can be retried using the original key
  while the lobby process is alive. Real-money product buttons open the configured
  `/store/product/<id>` page when the catalog enables checkout. Checkout and payment history live
  on the web. [Economy](economy.md) · [Minecraft Usage Guidelines](https://www.minecraft.net/en-us/usage-guidelines)
- NexusCore supplies the unified role, supporter prefix, colour and other identity decorations.
  The comparison menu displays the active rank perks. The game queues use SocialService's server-side
  party operation, with the legacy party path for standalone or older control planes.
  [Queue order and hosting limits](controlplane.md)
- `lobby.visibility` stores the hide-players toggle in slot 0 as UTF-8 `0` or `1`.
  `lobby.parkour.<course-id>` stores the best time in milliseconds in slot 0 as UTF-8 decimal bytes.
  Both have Paper player data fallbacks. Parkour uses the lower of the local and network times when a
  player reconnects. A managed lobby also submits each finish asynchronously for the course leaderboard.
  [Preferences and identity](preferences.md) · [Parkour leaderboards](progression.md#parkour-times)
- Load NexusCosmetics on the lobby to equip and see pets, gadgets, trails and other cosmetics.
  The wardrobe NPC and item invoke its `/cosmetics` entry point.

The two real-client smoke scenarios use standalone Paper. They exercise existing hosting and browser
flows, the game selector, exact-price store confirmation, the profile, the daily reward and a ranked
queue. Run `python3 tools/bots/local.py lobby` and `python3 tools/bots/local.py lobby-storefront`.
[Real-client testing](testing-e2e.md)
