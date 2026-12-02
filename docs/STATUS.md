# Project status · 2026-12-01

Nexus is a working monorepo for a Minecraft network: a Go control plane, Kubernetes operator, pod agent and autoscaler, Java Paper and Velocity plugins, and a React dashboard. Every component builds and its unit and contract tests pass. Real-client scenarios pass in local fixtures, and the core hosted-world lifecycle (create → hostname ping → idle hibernation with a verified final save → wake on ping with the world restored → delete with cleanup) passed twice on a local k3d cluster. The code is public at [HynixCorp/nexus](https://github.com/HynixCorp/nexus), where CI and image builds pass on `main`. Nexus has not run in production.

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
| Games | UHC (scenarios, host GUI, presets, spectators), Meetup, Hunger Games, SkyWars and FightClub, each on placeholder maps. | [Games](games/) |
| Lobby and survival | Lobby: queues, server browser, creation and management, plan-pause badges, custom-domain claim state and `/link`. Survival: persistent-world settings, role-aware local moderation and the `/server` menu, whose plan tile shows a plan pause. NexusCore's `PlanPause` and the client library's `LinkCodeClient` are shared. | [Lobby](lobby.md) · [Survival](survival.md) |
| Web dashboard | Directory, owned servers, settings with live custom-domain claims, plans, a staff page that offers only the roles the viewer can grant, and a mock mode. | [Web](web.md) |
| Deployment | Helm chart with bundled NATS roles, NetworkPolicy and admission policy, plus runtime images, Terraform, Ansible and the local stack. | [Deployment](deployment.md) |

## Verification evidence

Results from the final integration pass on 2026-12-01.

| Check | Command | Result |
| --- | --- | --- |
| Go build and vet | `cd services && go build ./... && go vet ./...` | Pass |
| Go tests with PostgreSQL | `NEXUS_TEST_POSTGRES_URL=… go test -race -count=1 ./...` against a throwaway embedded PostgreSQL 17 | 9 of 11 packages pass. `cmd/controlplane` and `internal/controlplane` failed only in per-server NATS tests that another agent was changing at the time (review 3 #4). The PostgreSQL contracts passed for moderation, billing, domain leases, plan downgrades, directory paging and deletion cleanup. |
| JVM build and tests | `./gradlew build --console=plain` | Pass. 372 tests, 0 failures, 5 skipped (NATS integration tests without a broker). |
| Plugin jars | `./gradlew pluginJars --configuration-cache` | Pass. Configuration cache reused. |
| Protobuf | `cd proto && buf lint && buf breaking --against '../.git#branch=main,subdir=proto'` | Pass. The changes are additive. |
| Web | `cd web && pnpm install --frozen-lockfile && pnpm test && pnpm build` | Pass. 7 tests. |

Network roles pass (strict staff ranks, role catalog, Velocity and Paper bridges, grant matrix), at `2136def`:

| Check | Command | Result |
| --- | --- | --- |
| Go build, vet and tests with PostgreSQL | `cd services && go build ./... && go vet ./... && NEXUS_TEST_POSTGRES_URL=… go test -count=1 ./...` against a throwaway embedded PostgreSQL 18 | Pass, every package. Includes the grant matrix, strict denial of role-less proxy-vouched players, helper limits, the issuer-rank remap migration (up to 00004, insert 1/2/3 rows, migrate, check 20/40/60 and revocation, migrate down) and the `nexus.player.roles` event. `-race` passes for moderation, roles, nexusctl and the controlplane role tests. |
| Catalog drift | `go test ./internal/platform/roles/`, `cd web && pnpm test` | Pass. Both read `platform/client/src/main/resources/nexus/roles.json`. |
| JVM build and tests | `./gradlew build --console=plain` | Pass. 393 tests, 0 failures, 5 skipped (NATS integration tests without a broker). |
| Protobuf | `cd proto && buf lint && buf breaking --against '../.git#branch=main,subdir=proto'` | Pass. Additive: `GetPlayerRoles`, `PlayerRolesEvent`. |
| Web | `cd web && pnpm test && pnpm build` | Pass. 10 tests. |
| Real clients on a separate arm64 Mac (Temurin 25, Python 3.9.6, Go tools prebuilt on the laptop) | `python3 tools/bots/local.py <scenario>` | `moderation` (3) PASS 138 s and again 45 s at `2136def`; `lobby` PASS 23 s; `uhc-host` PASS 46 s; `survival-moderation` (3) PASS 25 s; `proxy` PASS 17 s at `2136def`. See [moderation through the proxy](testing-e2e.md#moderation-through-the-proxy). |

Real-client scenarios ([headless multiplayer](testing-e2e.md)): the release smoke at `fdaa144` passed all 15 runs in 511 s, including `moderation` and `survival-managed` against the control plane's Kubernetes-free development mode.

Kubernetes lifecycle ([k3d E2E](testing-k8s-e2e.md)): runs 4 and 5 (images from `8415145`) passed every scenario on a single-node k3d cluster: platform up, survival world via nexusctl with ResolveHost and a hostname status ping through Velocity, idle hibernation with a `kind=final` receipt bound to pod UID + retirement id and `RetirementConfirmed=True`, wake on ping with the world marker restored (≈12–15 s), delete with full version purge and MinIO user revocation, lobby backfill, and a headless bot joining through Velocity. The run's blocking findings (default Paper whitelist, runtime image build) and its medium findings (80% heap, hard-coded Velocity online mode) were fixed afterwards in `9bad25e`…`e42f97b`; a re-run to confirm them without the fixture workarounds is pending.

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
  - Paper applies role bundles only where it holds a control-plane credential. Minigame and CustomGame servers get one only with `auth.paperModeration`, so without it `host` and `nexus.uhc.moderate` from roles do not reach official game servers (custom-game owners keep their host powers).
  - A Velocity staff command granted mid-session executes at once but appears in the client's command list after the next server switch.
- **Scale and operations:**
  - The chart defaults to two control-plane replicas when per-server NATS is enabled; HA has only been tested in-process.
  - Matchmaking and directory performance have no load data.
  - Maps are placeholders.
  - There is no production deployment or incident history.
- **Test gaps:**
  - `survival-managed` still runs Paper with an unbound `server:<id>` token; `controlplane token --generation` now exists (`ba1f903`) so the fixture can switch to the bound token and cover world-scoped visibility/MOTD changes.
  - The k3d run needs a dedicated Docker memory budget (a shared 7.75 GiB Docker Desktop VM hit VM-wide OOM kills).

## Next steps

1. Re-run the k3d suite without the whitelist/Dockerfile/online-mode workarounds to confirm the post-run fixes, then add it to CI on a runner with a dedicated memory budget.
2. Switch `survival-managed` to a bound token via `controlplane token --generation`.
3. Load-test matchmaking, the directory and a 100-player UHC; size the chart for two or more control-plane replicas.
4. Replace placeholder maps; run `terraform validate`, then a staging deployment on the dedicated servers with one cloud burst pool.
5. Watch the first nightly `e2e.yml` run on GitHub and choose a license (the repository has none yet).
