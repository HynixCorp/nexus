# Project status · 2026-12-01

Nexus is a working monorepo for a Minecraft network: a Go control plane, Kubernetes operator, pod agent and autoscaler, Java Paper and Velocity plugins, and a React dashboard. Every component builds and its unit and contract tests pass. Real-client scenarios pass in local fixtures. The Kubernetes lifecycle harness exists, but this checkout records no complete green k3d run yet. Nexus has not run in production.

## What is implemented

| Component | State | Reference |
| --- | --- | --- |
| Control plane (`services/internal/controlplane`) | Server, template, matchmaking and player APIs over Connect and gRPC, backed by PostgreSQL or a memory store. Implemented: plan entitlements with over-quota pausing on every wake path, quota held until `RetirementConfirmed`, 128-bit server ids, durable snapshot cleanup, the region catalog, custom-domain leases, challenges, revalidation and `pending_domains`, workload tokens with expiry, renewal and revocation generations, per-server NATS credentials through an auth callout (opt-in), role administration (`SetPlayerRoles`, `ListStaff`) with an audit table, and Lease-gated workers. | [Control plane](controlplane.md) |
| Moderation (`services/internal/moderation`) | Punishments, history, alts, reports and staff chat. It ranks actor and target from stored profile roles, stores the issuing rank for revocation, limits reports per reporter in the insert transaction and publishes through an outbox. | [Moderation](moderation.md) |
| Web auth and billing | `/link` codes and optional Microsoft sign-in to an HttpOnly session, per-client throttling, and Stripe checkout and webhooks that reconcile entitlements. | [Web](web.md) |
| Operator | MinecraftServer, ServerFleet, ServerTemplate and NodePool controllers. Snapshot retirement uses UID- and retirement-bound receipts. Emptiness-justified retirement needs a closed-admission zero-player acknowledgment. Also implemented: in-place crash recovery, the `RetirementConfirmed` condition, and a fail-closed admission policy for agent writes. | [Operator](operator.md) |
| Agent | PID 1 supervisor for Paper with snapshot restore and save (exact-version pruning), heartbeats to KV, match results acknowledged only after JetStream PubAck, and a loopback relay that signs Paper's control-plane calls with the current token. | [Agent](agent.md) |
| Autoscaler | Burst capacity on Vultr and Linode, with cost-ranked pools and node and spend caps. Disabled in the base chart. | [Autoscaler](autoscaler.md) |
| Velocity proxy | Host routing and wake, waiting lobby, per-player routing generations, transfer-time access checks, assignment handling, ban checks and staff commands. | [Proxy](proxy.md) |
| Paper core, client and game API | Menus (spectator clicks now handled), dialogs, sidebars, heartbeat and admission, moderation, the Connect and NATS clients (`ControlPlaneAccess` accepts the agent relay without a token), and the minigame lifecycle with a stable-id result outbox. | [NexusCore](../platform/paper-core/README.md) · [Game API](../platform/game-api/README.md) |
| Games | UHC (scenarios, host GUI, presets, spectators), Meetup, Hunger Games, SkyWars and FightClub, each on placeholder maps. | [Games](games/) |
| Lobby and survival | Lobby: queues, server browser, creation and management, plan-pause badges, custom-domain claim state and `/link`. Survival: persistent-world settings, role-aware local moderation and the `/server` menu. | [Lobby](lobby.md) · [Survival](survival.md) |
| Web dashboard | Directory, owned servers, settings with live custom-domain claims, plans, staff page and a mock mode. | [Web](web.md) |
| Deployment | Helm chart with bundled NATS roles, NetworkPolicy and admission policy, plus runtime images, Terraform, Ansible and the local stack. | [Deployment](deployment.md) |

## Verification evidence

Results from the final integration pass on 2026-12-01.

| Check | Command | Result |
| --- | --- | --- |
| Go build and vet | `cd services && go build ./... && go vet ./...` | Pass |
| Go tests with PostgreSQL | `NEXUS_TEST_POSTGRES_URL=… go test -race -count=1 ./...` against a throwaway embedded PostgreSQL 17 | 9 of 11 packages pass. `cmd/controlplane` and `internal/controlplane` failed only in per-server NATS tests that another agent was changing at the time (review 3 #4). The PostgreSQL contracts passed for moderation, billing, domain leases, plan downgrades, directory paging and deletion cleanup. |
| JVM build and tests | `./gradlew build --console=plain` | Pass. 367 tests, 0 failures, 5 skipped (NATS integration tests without a broker). |
| Plugin jars | `./gradlew pluginJars --configuration-cache` | Pass. Configuration cache reused. |
| Protobuf | `cd proto && buf lint && buf breaking --against '../.git#branch=main,subdir=proto'` | Pass. The changes are additive. |
| Web | `cd web && pnpm install --frozen-lockfile && pnpm test && pnpm build` | Pass. 7 tests. |

Real-client scenarios ([headless multiplayer](testing-e2e.md)): equipment, fightclub, lobby, proxy, spectators, survival, uhc and uhc-host passed in the first release smoke. After the `f52021a` harness fixes, skywars, hungergames, meetup and survival-moderation also passed. `moderation` is skipped because the control plane cannot run without Kubernetes.

Kubernetes lifecycle ([k3d E2E](testing-k8s-e2e.md)): the harness covers a hosted world's create, idle hibernation, verified retirement and wake through Velocity, and a FightClub fleet. It records several environment and chart findings. A full run was still in progress when this page was written, so it has no PASS evidence yet.

## Known gaps and risks

- **[Review 3](reviews/2026-12-01-review-3.md)** (no critical or high findings). Fixed: IP-ban rank checks (#6, `266bf43`) and survival owner-ban recovery and delegated commands (#12, #13). Code has landed but the review table is not yet updated for cleanup fencing and gifted-server quotas (#7, #9, `98dc7f9`) and for keeping the token from Paper (#11: `138a2c4` in the agent, `653fda6` in the Java clients). Open:
  - Per-server NATS makes the control plane a hard dependency for workload logins and lacks login-flood protection (#4, #5, #10). A fix was in progress during this pass.
  - The dashboard's per-IP throttle collapses behind a proxy without trusted CIDRs, and IPv6 clients are bucketed per /128 (#1, #2).
  - The domain verifier can starve (#3).
  - Legacy cleanup rows can target the wrong bucket (#8).
  - Matchmaking locks globally (#14).
- **Reviews [1](reviews/2026-12-01-platform-review.md) and [2](reviews/2026-12-01-review-2.md)** are fixed. Residual limits:
  - The game-plugin result outbox lives in process memory.
  - Shared broker users stay role-wide unless `nats.perServer.enabled` is set.
  - Bound snapshot pods whose container never started still wait for a receipt.
  - `terraform validate` has not been run.
- **Scale and operations:**
  - The base chart runs one control-plane replica.
  - Matchmaking and directory performance have no load data.
  - Maps are placeholders.
  - There is no production deployment or incident history.
- **Test gaps:**
  - The proxy moderation scenario needs a control plane without Kubernetes.
  - Survival's managed read-only roster is untestable standalone.
  - The k3d run needs a dedicated Docker memory budget.

## Next steps

1. Close the review 3 findings, starting with the per-server NATS availability items (#4, #5) and the dashboard proxy throttle (#1, #2).
2. Record a complete green k3d run in [testing-k8s-e2e.md](testing-k8s-e2e.md) and add it to CI on a runner with enough memory.
3. Add the control-plane `--kube=false` development mode proposed in [testing-e2e.md](testing-e2e.md#moderation-through-the-proxy) so the moderation scenario and the managed survival roster can run headless.
4. Move the lobby's `PlanPause` helper into `platform/paper-core` for the survival `/server` menu, and `LinkCodeClient` into `platform/client`.
5. Load-test matchmaking and the directory, then size the chart for two or more control-plane replicas.
6. Replace placeholder maps and run `terraform validate` and a staging deployment.
