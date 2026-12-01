# NexusSurvival

Open **/server** or **/srv** inside a persistent world. The home screen shows the join address, player count, JVM uptime, TPS, average tick time, heap usage and idle policy. Click the invite tile, then the chat link to copy the address into Minecraft. The hosting plan tile displays a plan when projected in the server or runtime settings and opens the configured HTTPS dashboard. While the control plane marks the world as paused by its owner's plan (the `over-quota` tag, read with NexusCore's `PlanPause`), the tile turns into a barrier and says the world cannot wake until the plan covers it again.

## Access

| Role | In-world tools |
| --- | --- |
| Owner | World settings, local moderation of anyone else, directory visibility, MOTD, the read-only roster with directions for changing it, and confirmed **Sleep now** |
| Admin | World settings, local moderation of members and visitors, directory visibility, MOTD, the read-only roster and confirmed **Sleep now** |
| Member | Whitelist admission and building at protected spawn |
| Visitor | World information, invites and play outside protected spawn |

The plugin refreshes the owner, members and admins from `GetServer`. On a managed world, only a server-confirmed admin who is still a member receives admin access. Removing membership or demoting an admin revokes delegated access on the next successful refresh.

Owners and admins receive vanilla permissions for `time`, `weather`, `banlist`, `gamerule`, `difficulty` and `worldborder`. Owners also receive `gamemode`, `teleport`, `tp` and `whitelist`. Console and RCON retain their vanilla commands. Separately assigned operator or permission-provider grants still apply.

Delegated admins use these commands under `/server` (alias `/srv`).

| Command | Effect |
| --- | --- |
| `/server tp <online-player>` | Teleport yourself to a member or visitor |
| `/server gamemode <mode>` | Change your own game mode |
| `/server whitelist add\|remove <username>` | Add or remove a member or visitor from the local Paper whitelist. The roster independently admits members and managers. |

### Members and admins

A managed world shows its roster read-only. The world's own credential cannot add or remove members or change admins, so the plugin never sends those changes. **Members and admins** lists each member with their role for the owner and admins. The owner also gets a **Change members and admins** tile, which points to **My Servers → Members & whitelist** in the lobby and, when `members-url` is set, sends a clickable link to the world's page on the web dashboard. Changes made there reach the world on the next refresh (`refresh-seconds`, 30 by default).

A standalone world keeps its roster locally. There the owner picks a member or enters a Minecraft username, adds a player as a **Member** before selecting **Admin**, selects **Member** to demote an admin and **Visitor** to remove membership. Names resolve from Paper's cache or an asynchronous profile lookup. The owner role cannot be assigned.

### Local moderation

Owners and admins moderate with the plugin's own commands and the **Local bans** menu. Both run the same role check immediately before acting.

| Command | Effect |
| --- | --- |
| `/ban <player> [reason]` | Adds a UUID profile ban for an online or offline player and disconnects them |
| `/kick <player> [reason]` | Disconnects an online player |
| `/pardon <player>` (alias `/unban`) | Lifts a local profile ban |

| Actor | Can act against |
| --- | --- |
| Owner | Admins, members and visitors |
| Admin | Members and visitors |
| Member, visitor, command block | Nobody |

Nobody can act against the owner or against themselves, and an admin cannot pardon a profile that still manages the world. The server console and RCON belong to the host and are not restricted. Reasons are limited to 120 characters. These commands replace the vanilla ones on the bare labels. The vanilla versions stay reachable as `minecraft:ban`, `minecraft:kick` and `minecraft:pardon` for senders who hold those permissions from another source, such as an operator. Bans use Paper's UUID profile ban list, so `/banlist` shows them.

When a world starts or refreshes its roster, the plugin clears any local profile ban for the current owner's UUID and logs the pardon. It repeats the check before Paper evaluates the owner's login. This recovers worlds whose snapshots contain an owner ban in `banned-players.json`. IP bans and other admission checks still apply.

## Settings and persistence

- **World settings** reads live values. Difficulty, PvP, border diameter, TNT, fire spread, mob griefing, daylight cycle and keep-inventory apply across the currently loaded dimensions and persist with Paper's world data. Turning fire spread back on uses the vanilla radius for this version. The whitelist switch uses Paper's native whitelist configuration. Listed members and owners also pass its admission check. When it blocks a login, the online owner gets a message. An offline owner sees the most recent blocked name on return.
- **Visitor protection radius** protects a square around each dimension's spawn from direct visitor breaking, placing, block interaction and bucket use. Set it to zero to disable it. Paper's native spawn protection can apply independently.
- **Chat filter hook** consults a Bukkit `ServicesManager` provider implementing `us.jcedeno.nexus.survival.ChatFilter`. Providers must support async invocations. With no provider, normal Paper chat continues.
- **Visibility** and **MOTD** call `UpdateServer` with the acting owner's or admin's UUID, and the plugin applies the confirmed server response. Those are the only fields the plugin updates on a managed world.
- Legacy UUIDs in `roles.admins` on a managed world grant no access. The plugin clears an entry once the directory lists that player as an admin or once their membership has ended. While any remain, the server logs once per start that the owner can promote them from the lobby or the dashboard, and the owner's **Change members and admins** tile shows how many are waiting. Standalone worlds keep local member and admin lists and use them for private admission.
- The plugin configuration lives at `/data/plugins/NexusSurvival/config.yml` in a pod. Set `play-domain` (e.g. `play.example.com`) and `dashboard-url`. Set `members-url` to the dashboard's server page with `{id}` in place of the server ID, such as `https://nexus.example.com/servers/{id}`. Only absolute HTTPS URLs are offered to players. Set `slug` for a fallback join address or `plan` to label a standalone world's plan. Managed worlds use the projected `plan` setting when available. The agent snapshots these files with the world. Text overrides belong in `plugins/NexusSurvival/lang/en_US.yml`. Run `/link` in the lobby to sign in to the website with a Minecraft link code.

## Sleep, restore and backups

`NEXUS_IDLE_TIMEOUT_SECONDS` determines how long the operator waits after the last player leaves. Each transition to one player triggers a reminder explaining that grace period and automatic wake on join. The status menu shows the delay after departure, since an occupied world has no scheduled idle deadline. **Sleep now** asks the owner or an admin to confirm before submitting `StopServer`. The operator drains the pod and the agent saves the shutdown snapshot.

At managed startup the plugin reads the agent's loopback `/metrics` endpoint asynchronously. A restore-duration observation enables a one-time welcome for the first joining player. Fresh boots and reused volumes without a measured restore skip the notice. The backup tile accepts an optional `NEXUS_LAST_SNAPSHOT` reference or a `nexus.jcedeno.us/last-snapshot` settings entry containing the projected annotation JSON. It shows when details are unavailable. Periodic snapshots remain the agent's responsibility.

## Local development

Use Java 25 and run `./gradlew :servers:survival:build`, then `./gradlew :servers:survival:runServer`. Join the local Paper 26.3 server and open `/srv`. A fresh dev run binds to loopback and opens admission for the first player. Existing server properties and whitelists are preserved. In standalone mode the first joining UUID becomes the owner and is saved for later sessions. To preselect an owner, run `./gradlew -Dnexus.owner=<UUID> :servers:survival:runServer`. Direct JVM launches also support NexusCore's `-Dnexus.ownerUuid=<UUID>`. Standalone uses the local world on disk and hides the managed sleep action.

## Promotion candidates / platform requests

1. Include `nexus-survival.jar` alongside `nexus-core.jar` in the runtime image and the persistent survival template's plugin list.
2. Add `AgentLocalService.RequestBackup(RequestBackupRequest{request_id}) -> RequestBackupResponse{operation_id}` behind an owner-authorized platform action. Have the agent deduplicate and serialize requests with periodic and shutdown snapshots and own the flush. This would support **Back up now**. A standalone Paper flush cannot produce an S3 snapshot, so the current menu omits this action.
3. Expose the latest snapshot reference (key, size and creation time) and an optional boot restore duration on `ServerIdentity` or a read-only agent status RPC. The existing CR annotation is not normally projected into the JVM.
