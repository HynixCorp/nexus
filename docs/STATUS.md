# Project status · 2026-12-02

Nexus is a working monorepo for a Minecraft network: a Go control plane, Kubernetes operator, pod agent and autoscaler, Java Paper and Velocity plugins, and a React dashboard. Every component builds and its unit and contract tests pass. Real-client scenarios pass in local fixtures, and the core hosted-world lifecycle (create → hostname ping → idle hibernation with a verified final save → wake on ping with the world restored → delete with cleanup) passed twice on a local k3d cluster. The code is public at [HynixCorp/nexus](https://github.com/HynixCorp/nexus), where CI and image builds pass on `main`. The 2026-12-02 wave added seven classic games with modern twists, the money loop (economy and store, cosmetics, progression with a battle pass and ranked play, social, growth) and a storefront in the lobby and on the web; review 4 of that work is closed. A third wave added persistent modes (SkyBlock, Prison, Lifesteal SMP, KitPvP) on declarative official realms, tournaments and seasonal events, Hosting v2, the NexusGuard fair-play plugin, consistent online snapshots, load testing and four translations; review 5 of that work is closed. A fourth wave added seven more classic games (Walls, Capture the Wool, Races, Pillars, Wool Battle, Defusal, Egg Wars), opt-in Bedrock crossplay, a staff web panel, production alerts, backups and runbooks, Stripe verification against stripe-mock, prerendered localized web pages, official-only game-server moderation and the AGPL-3.0-only license; review 6 is closed and the full network passed a live k3d run. Review 7, a production-readiness pass, fixed 35 defects across every area; it stopped early, so some areas still need review. Nexus has not run in production.

## What is implemented

| Component | State | Reference |
| --- | --- | --- |
| Control plane (`services/internal/controlplane`) | Server, template, matchmaking and player APIs over Connect and gRPC, backed by PostgreSQL or a memory store. Implemented: plan entitlements with over-quota pausing on every wake path, quota held until `RetirementConfirmed`, 128-bit server ids, durable snapshot cleanup, the region catalog, custom-domain leases, challenges, revalidation and `pending_domains`, workload tokens with expiry, renewal and revocation generations, per-server NATS credentials through an auth callout (opt-in), role administration (`SetPlayerRoles`, `ListStaff`, `GetPlayerRoles`) with the catalog's grant matrix, an audit table and `nexus.player.roles` events, and Lease-gated workers. | [Control plane](controlplane.md) |
| Moderation (`services/internal/moderation`) | Punishments, history, alts, reports and staff chat. It ranks actor and target strictly from stored profile roles (a proxy-vouched player without a staff role is refused), enforces each action's least rank including the helper mute bound, stores the issuing rank for revocation, limits reports per reporter in the insert transaction and publishes through an outbox. | [Moderation](moderation.md) |
| Network roles | One catalog (`platform/client/.../nexus/roles.json`) of eight roles with ranks, prefixes, inherited permission bundles and grant rules. Velocity and Paper apply the bundles and refresh them on `nexus.player.roles`; Paper shows role prefixes in chat and the tab list. Go and web tests fail on drift from the catalog. | [Roles](roles.md) |
| Web auth and billing | `/link` codes and optional Microsoft sign-in to an HttpOnly session, per-client throttling, and Stripe checkout and webhooks that reconcile entitlements. | [Web](web.md) |
| Operator | MinecraftServer, ServerFleet, ServerTemplate and NodePool controllers. Snapshot retirement uses UID- and retirement-bound receipts. Emptiness-justified retirement needs a closed-admission zero-player acknowledgment. Also implemented: in-place crash recovery, the `RetirementConfirmed` condition, and a fail-closed admission policy for agent writes. | [Operator](operator.md) |
| Agent | PID 1 supervisor for Paper with snapshot restore and save (exact-version pruning), heartbeats to KV, match results acknowledged only after JetStream PubAck, and a loopback relay that signs Paper's control-plane calls with the current token. | [Agent](agent.md) |
| Autoscaler | Burst capacity on Vultr and Linode, with cost-ranked pools and node and spend caps. Disabled in the base chart. | [Autoscaler](autoscaler.md) |
| Velocity proxy | Host routing and wake, waiting lobby, per-player routing generations, transfer-time access checks, assignment handling, ban checks, staff commands and the network role permission bridge. | [Proxy](proxy.md) |
| Paper core, client and game API | Menus (spectator clicks now handled), dialogs, sidebars, heartbeat and admission, moderation, the Connect and NATS clients (`ControlPlaneAccess` accepts the agent relay without a token), and the minigame lifecycle with a stable-id result outbox. | [NexusCore](../platform/paper-core/README.md) · [Game API](../platform/game-api/README.md) |
| Games | Twelve games on procedural or placeholder maps: UHC (scenarios incl. Wind Walker, Trial Run and Crafter's Ban, host GUI, presets, spectators), Meetup, Hunger Games, SkyWars (Insane, Vault, Elytra Start) and FightClub with modern modes; Bed Wars (solo/doubles/fours, weekly mutators), Duels (16 concurrent arenas, 12 kits, ranked), The Bridge (ranked), Build Battle (incl. Guess the Build), Murder Mystery (4 modes), TNT Games (6 modes) and Arcade (7 party games). Every game emits documented stats and calls the cosmetic hooks; private custom templates default to private. | [Games](games/) |
| Economy and store | Coins from verified matches with daily caps, gems from Stripe packs, a double-entry ledger, a 66-item cosmetic catalog, loadouts, gifting with price binding, Lantern and Beacon supporter ranks (stipend, queue priority, private-game slots, saved layouts, party size), the `season-1` premium pass, creator codes and payouts, and refund/chargeback recovery. | [Economy](economy.md) |
| Progression and ranked | Stats, network levels with anti-farm XP, daily and weekly quests, achievements, battle pass, cached leaderboards (incl. winstreaks and fastest parkour times), private profiles, and seasonal Elo for ranked Duels and Bridge with widening windows and a repeated-pairing cap. | [Progression](progression.md) |
| Match result trust | Results enter through a workload-authenticated control-plane RPC that checks the reporting server, template, mode, freshness and every participant's proxy-observed presence, then sign them onto a dedicated JetStream stream; every reward consumer verifies the signature. Player-hosted games pay rewards only with a template opt-in. | [Agent](agent.md) · [Architecture](../ARCHITECTURE.md) |
| Social | Friends with presence, cross-proxy private messages with block/mute enforcement, parties that queue together, and guilds with chat, tags and XP. | [Social](social.md) |
| Growth | Votifier v1/v2, vote parties, daily login streaks, referrals paid after a verified play milestone, Discord linking and announcements, and revenue/retention analytics with retention limits and player-data deletion. | [Growth](growth.md) |
| Preferences and identity | Network player preferences (layouts, quick-buy, visibility, parkour bests) scoped to the player's current server or web session, and one NexusCore name composition for chat, tab and name tags (role, supporter rank and colour, guild tag, cosmetic title). | [Preferences](preferences.md) |
| Cosmetics | The nexus-cosmetics plugin: kill, death, victory, trail, cage, chat, title, pet, gadget and emote cosmetics with a wardrobe, performance caps and a visual-only contract, loaded on every lobby and minigame template. | [Cosmetics](cosmetics.md) |
| Persistent modes and realms | SkyBlock, Prison and Lifesteal SMP run as official persistent realms declared in the chart (`officialServers`) and reconciled by the control plane; KitPvP runs as an always-on FFA fleet (`kitpvp-ffa`). Their stats arrive as verified session results (presence, freshness, caps, template opt-in) that feed progression and economy. Periodic online snapshots quiesce Paper and flush plugin ledgers first. | [Realms](realms.md) · [Games](games/) |
| Tournaments and events | Single/double elimination, Swiss and round robin cups for Duels, Bridge, Bed Wars, SkyWars and UHC with private arenas, verified-result advancement and fixed prizes; seasonal events (bounded XP boosts, sale windows, featured modes, community goals) with role-gated scheduling and capacity caps. | [Tournaments](tournaments.md) |
| Hosting v2 | Checksum-pinned plugin marketplace, a redacted and audited owner console, restore points, signed world downloads and validated world import for player-hosted servers, all presence- and plan-scoped. | [Hosting](hosting.md) |
| NexusGuard | Server-side movement, combat, world and inventory checks with latency compensation, alert-only defaults, optional kicks and ranked-result holds for staff review. | [Guard](guard.md) |
| Localization | es_ES, pt_BR, fr_FR and de_DE for every game, the proxy and the dashboard, with a per-player `ui.locale` preference and a coverage check. Translations are machine-assisted and await native review. | [Localization](localization.md) |
| Wave-four games | Walls (classic and classes), Capture the Wool (classic, blitz), Races (Dropper, Deathrun, Parkour, Boat with fastest-time boards), Pillars, Wool Battle, Defusal (plant and defuse) and Egg Wars inside Bed Wars, each with private hosting. | [Games](games/) |
| Bedrock crossplay | Opt-in Geyser and Floodgate on Velocity with pinned jars, native Bedrock forms for key flows, Floodgate account linking, and Java-only ranked queues by default. | [Bedrock](bedrock.md) |
| Staff panel and operations | A rank-gated web staff panel (lookup, reports, punishments, ranked review, audit log, server overview); 23 alerts with runbooks, five dashboards, CNPG backups with a tested PITR drill and ledger verification, and a Helm test hook. | [Web](web.md) · [Operations](operations.md) |
| Payments | Stripe flows verified end to end against stripe-mock with signed webhook fixtures, plus `nexusctl economy stripe bootstrap` to create live products and prices. | [Payments](payments.md) |
| Lobby and survival | Lobby: a game selector for all twelve games with live counts and party queueing, an in-game store with confirmed coin and gem purchases, profile, quest board, battle pass, daily rewards, leaderboard holograms, social menus and a timed parkour; plus queues, server browser, creation and management, plan-pause badges, custom-domain claim state and `/link`. Survival: persistent-world settings, role-aware local moderation and the `/server` menu, whose plan tile shows a plan pause. NexusCore's `PlanPause` and the client library's `LinkCodeClient` are shared. | [Lobby](lobby.md) · [Survival](survival.md) |
| Web dashboard | Storefront (ranks, gems, cosmetics, battle pass, Stripe checkout with creator codes), wallet, inventory and purchase history, public game, profile, leaderboard and guild pages with SEO metadata, an admin revenue dashboard, legal pages, directory, owned servers, settings with live custom-domain claims, plans, a staff page that offers only the roles the viewer can grant, and a mock mode. | [Web](web.md) |
| Deployment | Helm chart with bundled NATS roles, NetworkPolicy and admission policy, plus runtime images, Terraform, Ansible and the local stack. | [Deployment](deployment.md) |

## Verification evidence

Review 7, at `ab669193`:

| Check | Command | Result |
| --- | --- | --- |
| Go build, vet and tests with PostgreSQL | `cd services && go build ./... && go vet ./... && NEXUS_TEST_POSTGRES_URL=… go test -count=1 ./...` | Pass, every package (22) |
| Go lint | golangci-lint v2.14.0 with `.github/golangci.yml` | 0 issues |
| JVM build and plugin jars | `./gradlew build pluginJars` | Pass. 689 tests, 0 failures, 5 skipped; 28 plugin jars. |
| Chart | strict `helm lint` (default, dev, prod), yamllint on renders, `deploy/helm/nexus/tests/resources.py` | Pass |
| Real clients on a separate arm64 Mac | `tools/bots/release-smoke.sh --built-plugins` | 45 of 47 passed in the full run. The two failures were in the fixtures and are fixed: Races fixtures finished below the new personal-best floors, and SkyBlock's island rescan outlasted a fixed pause. After the fixes, all four Races modes passed, and SkyBlock passed 4 of 4 repeat runs. |
| Review 7 | [Record](reviews/2026-12-02-review-7/README.md) | 35 fixes. Open: moderation lookups and reports from game servers aren't bound to players on that server. |

Wave four, at `5ab5ca7a`:

| Check | Command | Result |
| --- | --- | --- |
| Go build, vet and tests with PostgreSQL | `cd services && go build ./... && go vet ./... && NEXUS_TEST_POSTGRES_URL=… go test -count=1 ./...` | Pass, every package (22) |
| Go lint | golangci-lint v2.14.0 | 0 issues |
| JVM build, plugin jars, translation coverage | `./gradlew build pluginJars translationCoverage` | Pass. 674 tests, 0 failures, 5 skipped; 28 plugin jars. |
| Protobuf | `buf lint && buf breaking --against main` | Pass |
| Chart | strict `helm lint` (dev, prod), yamllint on four renders, rendered NATS role test, compose config, monitoring rule tests | Pass |
| Web | `pnpm test && pnpm build` | Pass. 32 tests, 734 prerendered files. |
| Real clients on a separate arm64 Mac | `tools/bots/release-smoke.sh --built-plugins` | All 47 runs pass, including every wave-four game and mode. |
| Live Kubernetes (k3d) | `tests/e2e/all.sh` (run 10, images at `fd90950d`) | Pass: Helm test hook, survival lifecycle with hibernate/wake/purge, lobby backfill, Hosting v2 plugin and restore, a verified match paying each wallet once, a two-player tournament arena, official SkyBlock with an online snapshot and session credit, and a Helm upgrade. Connected players are disconnected when Velocity rolls. |
| Load | `tools/load/run.sh` | Adaptive matchmaking dispatch: 20k-player backlog at 359 tickets/s (was 61). |
| Review 6 | [Tracker](reviews/2026-12-02-review-6.md) | 7 findings (1 high, 1 medium, 5 low), all fixed. |

Wave three, at `f7eeab7`:

| Check | Command | Result |
| --- | --- | --- |
| Go build, vet and tests with PostgreSQL | `cd services && go build ./... && go vet ./... && NEXUS_TEST_POSTGRES_URL=… go test -count=1 ./...` against an embedded PostgreSQL 18 | Pass, every package (21) |
| Go lint | golangci-lint v2.14.0 | 0 issues |
| JVM build, plugin jars, translation coverage | `./gradlew build pluginJars translationCoverage` | Pass. 618 tests, 0 failures, 5 skipped; 22 plugin jars; full coverage in four locales. |
| Protobuf | `buf lint && buf breaking --against main` | Pass (additive: hosting, tournaments, preferences, session results, guard flags) |
| Chart | `helm lint --strict` (dev, prod), yamllint on four renders, rendered NATS role test, compose config | Pass |
| Web | `pnpm test && pnpm build` | Pass. 24 tests. |
| Real clients on a separate arm64 Mac | `tools/bots/release-smoke.sh --built-plugins` | All 39 runs pass: every match scenario and modern mode, lobby and storefront, proxy, social, moderation, survival, spectators, eight-client FightClub, the KitPvP, Lifesteal, Prison and SkyBlock fixtures with their restart phases, and eight-client ranked Duels. |
| Load | `tools/load/run.sh`, Paper swarm | 20k-ticket matchmaking backlog drained at 64 tickets/s; batched directory/queue reads (p95 24→7 ms, 198→14 ms, 720→22 ms); two 100-player UHC runs and a 110-player lobby at ~15 ms MSPT. See [load testing](load-testing.md). |
| Review 5 | [Tracker](reviews/2026-12-02-review-5.md) | 11 findings (4 medium, 7 low), all fixed with tests. |

Classics and monetization wave, at `89647b9` (earlier evidence is in this file's git history):

| Check | Command | Result |
| --- | --- | --- |
| Go build, vet and tests with PostgreSQL | `cd services && go build ./... && go vet ./... && NEXUS_TEST_POSTGRES_URL=… go test -count=1 ./...` against an embedded PostgreSQL 18 | Pass, every package. The workstreams also ran `-race` on economy, billing, progression, growth, social, preferences and the control plane. |
| Go lint | golangci-lint v2.14.0 with `.github/golangci.yml` | 0 issues |
| JVM build and tests | `./gradlew build --console=plain` | Pass. 543 tests, 0 failures, 5 skipped (NATS integration tests without a broker). |
| Protobuf | `cd proto && buf lint && buf breaking --against '../.git#branch=main,subdir=proto'` | Pass. Additive: economy, progression, social, growth and preferences services, template `default_visibility`, `MatchResult.finished_at`. |
| Chart | `helm lint --strict` (dev, prod), yamllint on four renders, rendered NATS role test | Pass |
| Web | `cd web && pnpm test && pnpm build` | Pass. 20 tests; the storefront was also checked in a browser at 360 px and desktop widths in both themes. |
| Real clients on a separate arm64 Mac | `tools/bots/release-smoke.sh --built-plugins` | All 32 scenarios pass in 18 min: every game and modern mode, lobby and storefront, proxy, social, moderation, survival, spectators and an eight-client FightClub. Workstream runs also passed the eight-client ranked Duels fixture with rating updates and a saved-layout round trip. |
| Review 4 | [Tracker](reviews/2026-12-02-review-4.md) | 12 findings (2 high, 3 medium, 7 low), all fixed with tests. |

GitHub, at `10ba23e`:

| Check | Where | Result |
| --- | --- | --- |
| CI (`ci.yml`: Java, Go with golangci-lint v2.14.0, proto, deploy lint and rendered-chart checks) | GitHub Actions on push to `main` | Pass |
| Images (`images.yml`) | GitHub Actions, pushed to `ghcr.io/hynixcorp` | Pass |
| Dependency advisories | Dependabot | 0 open. The 28 initial pgx, nats-server and prometheus alerts were fixed in `897d630`. Go tests pass against memory and an embedded PostgreSQL 18 after the upgrade. |

## Known gaps and risks

- **[Review 3](reviews/2026-12-01-review-3.md)** (no critical or high findings): all 14 findings fixed (`e3af4d2`, `e218f0a`, `a4a3581`, `8415145`). Residual operational notes: external NATS needs `system.url` credentials; a running pod must be replaced to load a rotated broker password; legacy cleanup rows wait for a verified original bucket.
- **Reviews [1](reviews/2026-12-01-platform-review.md) and [2](reviews/2026-12-01-review-2.md)** are fixed. Residual limits:
  - The game-plugin result outbox lives in process memory.
  - Shared broker users stay role-wide unless `nats.perServer.enabled` is set.
  - Bound snapshot pods whose container never started still wait for a receipt.
  - `terraform validate` has not been run.
- **Network roles:**
  - Game servers read roles through the narrow `auth.gameServerReads` credential (on by default); moderation writes from game servers still need `auth.paperModeration`.
  - A Velocity staff command granted mid-session executes at once but appears in the client's command list after the next server switch.
- **Wave four:**
  - Real Bedrock devices, a Stripe sandbox with the owner's account, hosted CI for the stripe-mock job, CNPG recovery from a production archive, and live proxy draining are not yet exercised.
  - A Velocity rollout disconnects players on that proxy (they reconnect immediately).
  - Network mutes are not enforced on player-hosted servers' chat: cancelling signed chat at Velocity disconnects modern clients.
  - In-game confirmation before a staff account signs in to the dashboard is a follow-up.
- **Wave three:**
  - Not exercised in a live cluster: official-realm hibernate/wake with online snapshots, hosting marketplace install and restore, a multi-server tournament cup, GrimAC alerts, live Discord.
  - Matchmaking drains at about 64 tickets/s because a single leader dispatches 64 tickets per pass.
  - A Paper crash can lose about a second of session stats; node loss rolls realms back to the last snapshot (five minutes by default).
  - Translations are machine-assisted and have not had native review.
- **Monetization wave:**
  - Not exercised live: Stripe test-mode checkout with real Price IDs, Discord, real server lists, and managed (non-standalone) lobby checkout.
  - Match admission keeps recent presence history in control-plane memory, so a restart can reject a legitimate result from a player who left just before it.
  - Queue priority, private-game slots, parkour leaderboards and most preference adopters are verified by unit and contract tests; live preference coverage is the Duels round trip.
  - Party seating on the same team through the real proxy is unit-tested; the standalone fixtures don't route through Velocity.
  - Lobby holograms and NPCs have no measurement at 100+ players.
- **Scale and operations:**
  - The chart defaults to two control-plane replicas when per-server NATS is enabled; HA has only been tested in-process.
  - Matchmaking and directory performance have no load data.
  - Maps are placeholders.
  - There is no production deployment or incident history.
- **Test gaps:**
  - `survival-managed` still runs Paper with an unbound `server:<id>` token; `controlplane token --generation` now exists (`ba1f903`) so the fixture can switch to the bound token and cover world-scoped visibility/MOTD changes.
  - The k3d run needs a dedicated Docker memory budget (a shared 7.75 GiB Docker Desktop VM hit VM-wide OOM kills).

## Next steps

1. Finish review 7: bind moderation lookups and reports from game servers to players on that server, then review the operator, web dashboard, Helm network policies and alerts, and the games it did not reach (see the [record](reviews/2026-12-02-review-7/README.md)).
2. Add the k3d suite to CI on a runner with a dedicated memory budget (it passed locally in run 10).
3. Switch `survival-managed` to a bound token via `controlplane token --generation`.
4. Run a staging load test with realistic UHC movement and mining, size cgroups from it, and raise the matchmaking dispatch batch if queues need more than 64 tickets/s.
5. Replace placeholder maps; run `terraform validate`, then a staging deployment on the dedicated servers with one cloud burst pool.
6. Configure Stripe test mode with real Price IDs and run checkout, subscription renewal, refund and chargeback end to end; then Discord and one real server list.
7. Get native-speaker review of the four translations before promoting in those markets.
8. Fix the two remaining GitHub end-to-end failures. The nightly suite (`e2e.yml`) passes 45 of 47 on GitHub's Linux runners:
   - `social` fails on every Linux run but passes on the arm64 Mac. The proxy handles `/party invite` and `/party accept`, but forwards `/party queue` to the lobby server, which answers with an unknown-command error.
   - The `survival-managed` and `survival-moderation` menu and shutdown checks time out intermittently on the slower runner.

   The stripe-mock job passes. The license is AGPL-3.0-only.
