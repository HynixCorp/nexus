# Network roles

A player's network roles live on their profile (`PlayerProfile.roles`). They decide moderation authority in the control plane, which roles the player may grant, the in-game permissions Velocity and Paper give them, and the prefix before their name in chat and the tab list. The rule is strict: **no staff role, no staff powers.** A permission plugin can still show a staff command, but the control plane refuses a staff action from a player without the required role.

The single catalog is [`platform/client/src/main/resources/nexus/roles.json`](../platform/client/src/main/resources/nexus/roles.json). Velocity and Paper load it. The control plane's rules ([`services/internal/platform/roles`](../services/internal/platform/roles/roles.go)) and the dashboard ([`web/src/hosting.ts`](../web/src/hosting.ts)) keep their own copies of the role IDs, ranks and grant rules, and tests in both read the catalog and fail when they drift. Paid plans and entitlements are separate and unaffected.

## Roles

Staff roles from the highest rank down, then roles without a rank. A role inherits the permission bundles of the roles in its *Inherits* column.

| Role | Rank | Inherits | Can do | Grants and removes |
| --- | ---: | --- | --- | --- |
| `owner` | 50 | admin | Everything an admin can. The only player role that names admins. | admin and every role below it |
| `admin` | 40 | senior_moderator, host, builder | All moderation, resolving reports others claimed, `/nexusproxy`, `/alert`, `/send`, lobby setup (`nexus.lobby.admin`), `/nexus status` and `/nexus reload` | every role below admin |
| `senior_moderator` | 30 | moderator | Moderator powers plus punishments by IP digest. Lifts punishments issued at its rank or below. | helper |
| `moderator` | 20 | helper | Bans and temporary bans, mutes of any length, unban and unmute, history, alt lookups, resolving claimed reports, `/find`, UHC match moderation (`nexus.uhc.moderate`) | nothing |
| `helper` | 10 | — | Warnings, kicks, temporary mutes up to 24 hours, listing and claiming reports, report notifications, staff chat. No bans and no lifting punishments. | nothing |
| `media` | — | — | Display prefix only | nothing |
| `host` | — | — | Hosting official and custom events: `nexus.uhc.host`, `nexus.hungergames.host`, `nexus.skywars.host`, `nexus.meetup.host`, `nexus.fightclub.host` | nothing |
| `builder` | — | — | Building in the lobby in Creative mode (`nexus.lobby.build`) | nothing |

An operator credential (`admin:<name>`) outranks every player (rank 60) and may set any roles, including `owner`. A direct `moderator:<name>` credential and the staff proxy's console act at moderator rank without these per-action limits.

The control plane enforces the moderation column for staff players acting through the proxy, whatever their in-game permissions say. Helpers' longest mute is `NEXUS_MODERATION_HELPER_MAX_MUTE` (default `24h`). In each of the five classic games, the custom game owner can host. The corresponding host node also grants those controls. There is no separate build server, so `builder` covers the lobby only. No full-server bypass exists, so `media` grants no gameplay perk.

### In-game permission bundles

| Role | Nodes it adds to what it inherits |
| --- | --- |
| `helper` | `nexus.moderation.warn`, `.kick`, `.tempmute`, `.reports.view`, `.reports.claim`, `.reports.notify`, `.staffchat` |
| `moderator` | `nexus.moderation.ban`, `.tempban`, `.unban`, `.mute`, `.unmute`, `.history`, `.alts`, `.reports.resolve`, `nexus.proxy.find`, `nexus.uhc.moderate` |
| `admin` | `nexus.proxy.admin`, `nexus.proxy.alert`, `nexus.proxy.send`, `nexus.lobby.admin`, `nexus.status`, `nexus.reload` |
| `host` | `nexus.uhc.host`, `nexus.hungergames.host`, `nexus.skywars.host`, `nexus.meetup.host`, `nexus.fightclub.host` |
| `builder` | `nexus.lobby.build` |

`nexus.moderation.report` stays granted to everyone by NexusCore's plugin description.

## Who grants what

`SetPlayerRoles` replaces a player's complete role set. A signed-in player may only **add or remove** roles their own roles grant (the table above), never change their own roles, and never change a player whose staff rank equals or exceeds theirs. Roles the player cannot grant must stay as they are. For example, a senior moderator can add or remove `helper` on a moderator who also hosts, but cannot remove `moderator` or `host`. `ListStaff` is open to every player whose roles grant something, and to operator credentials. Every applied change adds an audit row ([moderation guide](moderation.md#audit-log)).

The dashboard's **Staff** page and `nexusctl players roles set` use these rules. The page shows only the roles the viewer can grant.

## Name the first owner

No role exists after installation. Run these steps where the control plane's signing key is available. Reach the API through port-forwarding or your management endpoint.

```sh
export NEXUS_CONTROLPLANE_URL=http://127.0.0.1:8080
export NEXUS_TOKEN=$(nexusctl tokens mint -key /secure/nexus/jwt.pem -role admin -id ops -ttl 15m)
PLAYER_UUID=00000000-0000-0000-0000-000000000000   # the owner's Minecraft UUID

nexusctl players roles set -reason 'first owner' "$PLAYER_UUID" owner
nexusctl players roles get "$PLAYER_UUID"
unset NEXUS_TOKEN
```

The owner then signs in to the dashboard and names admins on the **Staff** page. Admins name the rest of the staff, and senior moderators name helpers. The `-id` becomes the principal in the audit log. `nexusctl players roles set -h` lists the roles, and `-clear` removes every role.

## How roles reach the servers

- **Velocity.** NexusProxy wraps the permission function installed before it at `PermissionsSetupEvent`. The wrapper returns TRUE for nodes in the player's role bundle and asks the previous function (LuckPerms, or Velocity's default) about every other node. Roles arrive with the login's `TouchProfile` reply ([proxy guide](proxy.md#network-roles)).
- **Paper.** NexusCore reads a joining player's roles with `GetPlayerRoles` off the server thread during `AsyncPlayerPreLoginEvent`, attaches the bundle through one `PermissionAttachment` at join and removes it at quit. Attachments from other plugins, such as a survival world's owner and admin grants, are separate and keep working. Lobbies and player-owned worlds have role lookup scope. For Minigame, CustomGame and official realm workloads, the default `auth.gameServerReads` grants role lookups for players on that server. Local hosting permissions cannot authorize staff RPCs or reports from a player-owned workload ([NexusCore](../platform/paper-core/README.md#network-roles)).
- **Changes.** A successful `SetPlayerRoles` publishes a `PlayerRolesEvent` on `nexus.player.roles`. Velocity and Paper re-read the online player's roles and reapply the bundle without a relog. Both also re-read every online player's roles every 60 seconds, and Velocity again after a broker reconnect, so a missed event heals. A player whose roles cannot be read keeps their previous roles, and a newly joined player without readable roles holds none.
- **Moderation.** The control plane reads roles on every staff request, so a change applies to the next action. See the [staff hierarchy](moderation.md#staff-hierarchy).

Velocity sends a client its command list when it connects to a backend, so a staff command granted mid-session appears in tab completion after the next server switch. Typing it works at once.

## Display

Paper puts the prefix of the player's highest display role, the first held role in catalog order that has a prefix, before their name in chat and the tab list. NexusCore's `roles.display-name` message formats it (`<role><name>`). Chat decorates the name passed to whatever chat renderer is installed, so a game's own chat format keeps working. The tab list name is only set while it is still the plain player name, so a game that colours the tab list by team keeps control of it. Turn either off with `roles.display.chat` or `roles.display.tab-list` in NexusCore's `config.yml`.

## Override the catalog on one server

Place a `roles.json` in the plugin's data folder: `plugins/NexusCore/roles.json` on Paper, `plugins/nexus-proxy/roles.json` on Velocity. It uses the catalog's shape and may contain comments. For each listed role it can change `name` and `prefix`, add permission nodes, and remove nodes with a leading `-`. A removed node also leaves the roles that inherit it. Ranks, grants and inheritance cannot be overridden, because the control plane enforces them; unknown roles are ignored with a warning, because the control plane cannot assign them.

```json
{
  // plugins/NexusCore/roles.json
  "roles": [
    {"id": "builder", "permissions": ["worldedit.wand", "minecraft.command.gamemode"]},
    {"id": "media", "prefix": "<gold><bold>CREATOR</bold></gold> "},
    {"id": "moderator", "permissions": ["-nexus.uhc.moderate"]}
  ]
}
```

Reload with `/nexus reload roles` on Paper or `/nexusproxy reload` on Velocity. A malformed override is reported and the canonical catalog is used at startup. On reload it is refused and the previous catalog stays active. Nodes are exact: neither Paper nor Velocity expands wildcards, although a Bukkit parent permission still grants its children.

## Permission plugins such as LuckPerms

Role bundles only add permissions. Everything outside a player's bundle, including an explicit denial, is decided by the permission plugin or the server default, so LuckPerms keeps working for every node it manages. LuckPerms can still grant a staff command to someone without a role. Velocity then runs the command, and the control plane refuses the action because the player holds no staff role. Give staff powers through roles, and keep LuckPerms for server-local permissions.

Turn the bridge off with `roles-enabled: false` on Velocity or `roles.enabled: false` (`NEXUS_ROLES_ENABLED=false`) on Paper. The control plane's strict rank check stays on either way.
