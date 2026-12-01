# NexusSurvival

Open **/server** or **/srv** inside a persistent world. The home screen shows the join address, player count, JVM uptime, TPS, average tick time, heap usage, hosting plan and idle policy. Click the invite tile, then the chat link to copy the address into Minecraft. The dashboard tile opens a configured HTTPS account or upgrade page.

## Access

| Role | In-world tools |
| --- | --- |
| Owner | World settings, local moderation, directory visibility, MOTD, membership, admin delegation and confirmed **Sleep now** |
| Admin | World settings, local moderation, directory visibility, MOTD and confirmed **Sleep now** |
| Member | Whitelist admission and building at protected spawn |
| Visitor | World information, invites and play outside protected spawn |

The plugin refreshes the owner, members and admins from `GetServer`. On a managed world, only a server-confirmed admin who is still a member receives admin access. Removing membership or demoting an admin revokes delegated access on the next successful refresh. The owner role cannot be assigned from the menu.

Owners and admins receive Paper permission attachments for `minecraft.command.gamemode`, `teleport`, `tp`, `time`, `weather`, `kick`, `ban`, `banlist`, `pardon`, `whitelist`, `gamerule`, `difficulty` and `worldborder` (each under `minecraft.command.`). The plugin never sets OP. Operators and other permission providers retain their separately assigned privileges.

**Members and admins** accepts a Minecraft username or lets the owner select a current member. Add a player as a **Member** before selecting **Admin**. Select **Member** to demote an admin or **Visitor** to remove membership. Names resolve from Paper's cache or an asynchronous profile lookup. **Local bans** uses Paper's UUID profile ban list and supports banning by username and lifting a selected ban. Menu bans disconnect an online target immediately.

## Settings and persistence

- **World settings** reads live values. Difficulty, PvP, border diameter, TNT, fire spread, mob griefing, daylight cycle and keep-inventory apply across the currently loaded dimensions and persist with Paper's world data. Turning fire spread back on uses the vanilla radius for this version. The whitelist switch uses Paper's native whitelist configuration. Listed members and owners also pass its admission check. When it blocks a login, the online owner gets a message. An offline owner sees the most recent blocked name on return.
- **Visitor protection radius** protects a square around each dimension's spawn from direct visitor breaking, placing, block interaction and bucket use. Set it to zero to disable it. Paper's native spawn protection can apply independently.
- **Chat filter hook** consults a Bukkit `ServicesManager` provider implementing `us.jcedeno.nexus.survival.ChatFilter`. Providers must support async invocations. With no provider, normal Paper chat continues.
- **Visibility**, **MOTD**, membership and admin delegation call `UpdateServer` with the acting player's UUID. Owners control the roster. The plugin applies access changes from the confirmed server response. If the control plane restricts admin delegation to lobby credentials, use **My Servers → Members & whitelist** in the lobby.
- On managed startup, the plugin attempts to migrate legacy UUIDs in `roles.admins` that are still members. It clears entries confirmed in the directory and entries whose membership has ended. If the world credential lacks permission to migrate them, the pending UUIDs remain in `roles.admins` and the server logs where to promote them. Standalone worlds keep local member and admin lists and use them for private admission.
- The plugin configuration lives at `/data/plugins/NexusSurvival/config.yml` in a pod. Set `play-domain` (e.g. `play.example.com`) and `dashboard-url`. `slug` and `plan` provide optional fallbacks when platform data is unavailable. The agent snapshots these files with the world. Text overrides belong in `plugins/NexusSurvival/lang/en_US.yml`. Run `/link` in the lobby to sign in to the website with a Minecraft link code.

## Sleep, restore and backups

`NEXUS_IDLE_TIMEOUT_SECONDS` determines how long the operator waits after the last player leaves. Each transition to one player triggers a reminder explaining that grace period and automatic wake on join. The status menu shows the delay after departure, since an occupied world has no scheduled idle deadline. **Sleep now** asks the owner or an admin to confirm before submitting `StopServer`. The operator drains the pod and the agent saves the shutdown snapshot.

At managed startup the plugin reads the agent's loopback `/metrics` endpoint asynchronously. A restore-duration observation enables a one-time welcome for the first joining player. Fresh boots and reused volumes without a measured restore skip the notice. The backup tile accepts an optional `NEXUS_LAST_SNAPSHOT` reference or a `nexus.jcedeno.us/last-snapshot` settings entry containing the projected annotation JSON. It shows when details are unavailable. Periodic snapshots remain the agent's responsibility.

## Local development

Use Java 25 and run `./gradlew :servers:survival:build`, then `./gradlew :servers:survival:runServer`. Join the local Paper 26.3 server and open `/srv`. A fresh dev run binds to loopback and opens admission for the first player. Existing server properties and whitelists are preserved. In standalone mode the first joining UUID becomes the owner and is saved for later sessions. To preselect an owner, run `./gradlew -Dnexus.owner=<UUID> :servers:survival:runServer`. Direct JVM launches also support NexusCore's `-Dnexus.ownerUuid=<UUID>`. Standalone uses the local world on disk and hides the managed sleep action.

## Promotion candidates / platform requests

1. Permit the existing admin membership fields in `ServerService.UpdateServer` when a persistent server's scoped credential targets its own server and the actor matches the stored owner. This enables in-world delegation and automatic migration of legacy co-owners.
2. Include `nexus-survival.jar` alongside `nexus-core.jar` in the runtime image and the persistent survival template's plugin list.
3. Add `AgentLocalService.RequestBackup(RequestBackupRequest{request_id}) -> RequestBackupResponse{operation_id}` behind an owner-authorized platform action. Have the agent deduplicate and serialize requests with periodic and shutdown snapshots and own the flush. This would support **Back up now**. A standalone Paper flush cannot produce an S3 snapshot, so the current menu omits this action.
4. Expose the latest snapshot reference (key, size and creation time) and an optional boot restore duration on `ServerIdentity` or a read-only agent status RPC. The existing CR annotation is not normally projected into the JVM.
