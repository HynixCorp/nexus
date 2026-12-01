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
| Server Browser | Browse public worlds and custom games by player count, creation date or name. Filter by game and search names, slugs or descriptions. |
| Create Server | Choose a template and enter a name, visibility, region and the options supplied by the template. Watch startup and join when ready. |
| My Servers | Join owned or shared servers and copy their addresses. Owners can start or stop servers, edit settings and MOTDs, manage members and visibility, request DNS records, or confirm deletion. |
| Profile & Stats | View per-game stats, rankings, current plan and server quota. The hosting plan menu can link to an upgrade page. |
| Lobby Selector and Party | Switch lobby instances, invite someone by username, accept an invite and view or leave the party. |

Closing the progress menu leaves its automatic transfer active. Use **Cancel transfer** or
`/lobby cancel` to stay in the lobby. Use the leave-queue item or `/lobby leavequeue` to cancel a ticket.

## Configure the lobby

Edit the files under `plugins/NexusLobby/` and run `/lobby reload`. The shipped resources are under
`lobby/src/main/resources/`.

- `config.yml` controls the spawn, protection movement settings, launch pads, display positions, transfer
  timeout, refresh intervals, region choices, and plan details. Set `play-domain` to your network's
  wildcard domain and `plans.upgrade-url` to your HTTPS plans page.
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

In the current control plane, `StartServer` authorizes owners and members. Public guests can wake
servers through a dedicated-address login handled by Velocity. When a guest wake is denied in the
browser, the lobby gives the guest a copyable address. Automatic guest wake from the browser needs
a lobby-authorized wake request that checks public visibility, or an authorized proxy-mediated
route. Queue assignments and end-to-end transfers should be verified on the deployed stack.

For settings updates, the control-plane contract treats an empty value as resetting a key. Clearing
a multi-select with a nonempty template default restores that default on templates configured that way.
