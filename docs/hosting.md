# Hosting tools for managed worlds

Open **My servers → Settings → Hosting tools** in the dashboard, or open **/server** inside a hosted survival world. The owner manages plugins, backups and world imports. Delegated admins can use the live console through the dashboard or in game. The lobby's server management menu links each role to the corresponding dashboard tools.

Dashboard requests act as the signed-in player. A lobby workload request requires fresh proxy-reported presence on that lobby. Hosted-world credentials are scoped to the world they serve and require player presence there for in-game tools.

## Plan limits

Limits are per world and apply to the owner's current account.

| Plan | Plugin slots | Manual restore points | World ZIP | Console |
| --- | ---: | ---: | ---: | --- |
| Free | 0 | 1 | | |
| Plus | 3 | 5 | 128 MiB | Included |
| Pro | 8 | 15 | 512 MiB | Included |

Active Lantern adds 1 plugin slot, 1 restore point and 64 MiB of upload capacity. Active Beacon adds 2 slots, 3 points, 128 MiB of upload capacity and console access. The highest active supporter tier applies. Catalog entries can require a minimum hosting plan and compatible template. A downgrade keeps existing restore points and plugin selections. The next boot applies only the selections still covered by the current entitlement, in catalog order.

## Plugins

Choose a reviewed release in the dashboard. The selected version remains pending until the agent prepares the next Paper process. The agent downloads the pinned JAR over HTTPS, checks its SHA-256, and moves the verified artifact into the reserved `nexus-owner-*.jar` namespace. Removal applies at the next boot. A failed download or integrity check leaves that release out of the boot and reports an error on the plugin page. Restart through the normal Hibernate and Wake controls whenever you want to apply changes. Packaged Nexus plugins are managed by the runtime image. Plugin settings persist with the server's snapshot.

On each hosted boot the agent accepts only the configured packaged links and the catalog releases authorized for that world. It verifies the checksum of any local catalog artifact before reuse. It moves other jars, Paper's remapped cache, and the Bukkit `plugins/update` directory to a quarantine outside `plugins/` and reports the paths in the agent log. Snapshots omit these paths. Restores skip plugin jars and update content in older archives.

The shipped catalog pins PatPat and MiniMOTD for Paper 26.3 Vanilla Survival. PatPat's matching client mod supplies its animations. MiniMOTD affects direct Paper status pings. The Nexus address gets its MOTD from Velocity. [PatPat](https://modrinth.com/plugin/patpat) · [MiniMOTD](https://modrinth.com/plugin/minimotd)

### Catalog review

Third-party jars run with Paper's privileges. Admit releases only after reviewing their source, dependencies, startup behavior, permissions, file access, network access and license. Reject releases that download executable content at runtime, expose a management listener, install permissions for world managers or require additional cluster credentials. Use the immutable Hangar or Modrinth artifact URL and keep the catalog's compatibility and minimum-plan fields current. Keep a previous approved release listed while supporting users who pinned it. Removing a release prevents its next boot.

Download the exact release, calculate its digest with `shasum -a 256`, add a new version entry and verify every shipped artifact before changing the chart:

```sh
cd services
NEXUS_VERIFY_HOSTING_CATALOG=1 go test ./internal/controlplane -run TestHostingCatalogChecksums -count=1
```

Test approved releases on the target Paper image and a disposable world before enabling the catalog in production. The checksum pins the reviewed bytes.

## Console

The console returns up to 32 recent Paper stdout lines per request. The agent keeps a 256-line buffer in memory and drops it on restart. The browser and the in-game menu poll with a per-runtime cursor. Hosted Paper disables IP logging. The agent also masks IPv4 and IPv6 literals and redacts player command traces, vanilla whispers, team chat and `/me` output in the owner and delegated-admin feed. Lines containing known runtime credentials, authorization fields, signed URLs or other common secret patterns are also redacted. Ordinary public chat and plugin log messages can appear in the feed. Review plugin logging before adding a catalog release because custom output can use formats outside these filters.

The default policy allows `list`, `say <message>`, `time query <daytime|gametime|day>`, `time set <day|night|noon|midnight|ticks>`, `weather <clear|rain|thunder>` and `difficulty [peaceful|easy|normal|hard]`. The control plane checks current membership and delegated role on every request. In-game calls also check that the proxy locates the player on the requesting world. Only the control plane can publish to the world-scoped console request subject. Agent replies bind the current pod UID and request ID. Each world has a shared allowance of eight accepted commands per rolling minute by default. `hosting_console_audit` records actor, world, command verb, time and delivery result. A command's arguments may contain private messages and are omitted from this audit. An unconfirmed result can mean Paper received the command before the broker reply was lost.

## Backups and world imports

- The Backups page lists the automatic snapshots still in storage and manual restore points. Creating a manual point for a running world uses a clean stop and final save, then starts the world again. Creating one while the world sleeps pins its last saved snapshot. The automatic retention policy continues alongside pinned points.
- Restoring a snapshot stops the world, waits for the operator to verify that the final-save receipt matches the retiring pod and request, pins the previous world, and then boots the selected archive. The replacement agent verifies the archive size and digest before committing it. The dashboard shows Saving and stopping, Preparing, Starting and the final result. Historical archives that predate per-archive integrity metadata may be downloaded. The current snapshot can use its existing latest-manifest checksum.
- A download link grants GET to one archive for five minutes. Periodic backups use the agent's [online save barrier](agent.md#lifecycle) for Paper and participating plugin stores. The `.tar.zst` archive is the existing Nexus backup format and includes world and server data covered by snapshot policy.
- Upload accepts a ZIP of a Vanilla Survival world with `level.dat` at the root or in a single enclosing folder. The signed PUT grants one staging key for five minutes and binds the ZIP's declared content length. The agent checks the stored object identity, validates the archive offline in a dedicated rooted staging directory and enforces compressed, expanded and entry-count limits. It imports the three vanilla dimensions' region, entity and point-of-interest files and the world level metadata. Uploaded plugins, datapacks, player data and server configuration stay outside the installed world.
- Hosted survival disables command blocks and defaults to canceling elevated commands on signs and hanging signs. Operators can opt in to exact read-only commands in NexusSurvival's `world.sign-commands` list. The supported values are `list`, `time query day`, `time query daytime` and `time query gametime`. Clicks in written books and lectern books send ordinary player commands, subject to the player's existing permissions.
- Each restore or import retains the immediately preceding world as **Previous world**, outside the manual-point quota. Older rollback archives resume normal retention unless separately pinned. A rejected archive leaves the previous world current.

[Paper 26.1 world storage layout](https://papermc.io/news/26-1/) · [Operator retirement contract](operator.md#snapshot-retirement-and-recovery)

## Chart configuration

Enable `hosting.enabled` when the chart uses per-server NATS grants and per-world MinIO or B2 snapshot credentials. Set `hosting.publicS3Endpoint` to a browser-accessible HTTPS API origin if the runtime's S3 endpoint is private. Preserve the signed host and object path end to end. Configure the bucket's CORS policy to allow PUT from the dashboard origin. Keep object reads private through signed GET. Apply a lifecycle rule for abandoned staging objects under `servers/*/uploads/` using the provider's prefix or lifecycle rule syntax, including noncurrent versions and incomplete multipart uploads. Keep uploads around for at least an hour so imports in progress have time to finish.

The chart includes [the default policy](../deploy/helm/nexus/hosting/default.yaml). Override limits or command rules in `hosting.policy`, and replace the plugin list as a unit. Outside Helm, set `NEXUS_HOSTING_CONFIG` to the policy file and `NEXUS_HOSTING_PUBLIC_S3` to the optional public origin for the control plane. Set `NEXUS_HOSTING=true` on the operator for matching runtime configuration. Keep those settings aligned when deploying. Configure the in-world dashboard link through NexusSurvival's `members-url` or `dashboard-url`, and the lobby link through `link.dashboard-url`.
