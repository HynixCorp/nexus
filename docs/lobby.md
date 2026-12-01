# Nexus lobby

The Paper lobby is the entry point for official games, hosted worlds and custom matches. Players use the
hotbar to open the game selector, community browser, My Servers, Create Server, profile, lobby selector
and party roster. The last slot toggles player visibility. A leave-queue item appears while queued.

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
under **My Servers**. The fixture queues accept and cancel tickets. Real assignments, recorded stats
and rankings require the network services.

## Player screens

| Screen | What players can do |
| --- | --- |
| Game Selector | Choose a game and mode, watch an official match, or host a custom game. Party leaders queue the roster together. |
| Server Browser | Browse public worlds and custom games by player count, creation date or name. Filter by game, search names or join a public or unlisted server by invite ID. |
| Create Server | Choose a template and enter a name, visibility, region and the options supplied by the template. Watch startup and join when ready. |
| My Servers | See your role (owner, admin or member), join, and copy an address or share an invite ID. Owners can manage membership, promote or demote existing members on persistent worlds, edit template settings and manage domains or deletion. Owners and admins see lifecycle, visibility and MOTD actions. A server paused by the plan limit carries a **PAUSED** badge. |
| Profile & Stats | View per-game stats, rankings, current plan and server quota. The hosting plan menu can link to an upgrade page. |
| Lobby Selector and Party | Switch lobby instances, invite someone by username, accept an invite and view or leave the party. |

Closing the progress menu leaves its automatic transfer active. Use **Cancel transfer** or
`/lobby cancel` to stay in the lobby. Use the leave-queue item or `/lobby leavequeue` to cancel a ticket.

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
  local cooldown after a failed request.
- `menus.yml` controls hotbar items and slots, game names and modes, icon overrides, and sounds.
  Use `icons.<item-id>` and `slots.<screen-id>.<item-id>` to override an individual tile. Production
  queue availability comes from `GetQueues`.
- `lang/en_US.yml` contains the MiniMessage copy. Place language overrides in the plugin data folder's
  `lang/` directory. When adding a translation, keep placeholders such as `<player>` and `<phase>`.

With `nexus.lobby.admin`, use `/lobby setspawn` at the desired arrival point, `/lobby npc add <game> [id]`
at a game selector position, and `/lobby npc remove <id>` to remove a selector. The lobby uses
Mannequins by default. Set `entity: armor-stand` on an NPC entry to use an ArmorStand. NPCs and
leaderboards are spawned as their chunks load. Creative players with `nexus.lobby.build` can edit the lobby.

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

## Promotion candidates

- Move the lobby's small `LinkCodeClient` into `platform/client` when another trusted issuer needs it.
- `PlanPause` (the `over-quota` tag and the refused-start check) would serve the survival plugin's
  `/server` menu from `platform/paper-core`.
