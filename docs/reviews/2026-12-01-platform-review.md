# Platform review — 2026-12-01 (wave 2, read-only reviewer)

Scope: operator, Velocity proxy, platform/client, platform/paper-core, platform/game-api (plus touched agent/control-plane paths).
Status column is updated by the agents that fix each finding.

| # | Sev | Area | Finding | Owner | Status |
|---|---|---|---|---|---|
| 1 | critical | operator | Agent Role can `patch` the whole MinecraftServer (image/env/secret refs) — restrict agent to the §3.6 annotations (ValidatingAdmissionPolicy) or a separate reporting resource. `services/internal/operator/access.go:19`, `pod.go:150` | hardening-ops | fixed — bound CEL policy and per-server patch scope |
| 2 | critical | proxy/NATS | Bundled NATS has no auth/subject permissions; Velocity trusts `nexus.player.assign` addresses for unknown servers and transfers before checking access. Role-scoped NATS users + verify assignment destinations with the control plane. `NexusProxyPlugin.java:137`, `ServerRegistry.java:113`, `deploy/helm/nexus/templates/nats.yaml:37` | proxy-fixes + integration | open |
| 3 | high | operator/controlplane | All game pods share the lobby control-plane token and shared AWS keys. Workload-specific tokens (role/sub per server); scope storage creds (snapshot prefix / read-only templates; none for ephemeral unless needed). `pod.go:131`, `service.go:177` | hardening-ops + integration | operator/agent fixed — scoped token and storage Secret delivery. Storage IAM depends on issuer configuration. |
| 4 | high | operator/agent | JVM crash → failed-pod backoff deletes pod and its emptyDir `/data` → world loss (survival template has no periodic backup). Preserve data across container failure / recover before deletion. `server.go:440`, `pod.go:230`, `agent/run.go:183` | hardening-ops | fixed — in-place recovery and default periodic backups |
| 5 | high | operator/agent | Periodic backup key can satisfy the final-snapshot check if the final upload fails → silent rollback on wake. Final-save receipt tied to pod UID + retirement id, verified against manifest. `server.go:303,339`, `run.go:226` | hardening-ops | fixed — pod and retirement receipt verified before deletion |
| 6 | high | operator/agent | Stop during restore exits before final snapshot; operator demands a newer key forever → wake blocked. Treat interrupted restore as unchanged world. `run.go:83`, `server.go:166,303` | hardening-ops | fixed — interrupted restore reuses the committed archive |
| 7 | high | operator/agent | S3 commit OK but annotation patch fails → world stuck Failed with no requeue. Persist retirement id in manifest; reconcile with backoff. `run.go:329`, `server.go:303` | hardening-ops | fixed — independent manifest read and reconciliation retry |
| 8 | high | operator/agent | Fleet scale-down can delete a server a player just joined (stale counts). Close admission first; require fresh agent ack of zero players for that drain. `server.go:145,352`, `agent/kubernetes.go:139` | hardening-ops | fixed — request-bound Paper admission and zero-player acknowledgement |
| 9 | high | operator | Runtime/spec drift retires ephemeral/custom servers mid-match. Defer disruptive updates until match ends unless forced. `server.go:231,330` | hardening-ops | fixed — defer during active games or occupancy unless forced |
| 10 | high | paper-core | Drain cancel never reopens admissions (`drainRequested` only set true). Assign from every heartbeat response. `HeartbeatStatus.java:113` | hardening-java | fixed: heartbeat responses restore admissions and advertised slots |
| 11 | high | game-api | Rejected ReportMatchResult is swallowed during recycle → lost stats. Stable result id + retryable outbox; idempotent ingestion. `DefaultGameSession.java:296`, `agent/local.go:83`, `controlplane/players.go:204` | game-api follow-up | fixed — stable UUID, retrying result outbox, bounded recycle flush and idempotent ingestion |
| 12 | high | client/proxy/matchmaker | Assignment lost if published before proxy subscription is ready / while disconnected; ticket removed on publish. Proxy ack or recoverable assignment record; gate readiness. `NatsNexusEvents.java:80`, `NexusProxyPlugin.java:73`, `matchmaking.go:236` | hardening-java + proxy-fixes + integration | client fixed: initial broker subscription readiness; proxy and matchmaker work tracked by their owners |
| 13 | medium | proxy | Stale async assignment overrides a newer routing choice (/hub, /join, party warp). Per-player routing generation. `NexusProxyPlugin.java:140,168` | proxy-fixes | open |
| 14 | medium | proxy | In-session `/join` denial disconnects the player. Send reason, keep connection. `NexusProxyPlugin.java:223` | proxy-fixes | open |
| 15 | medium | proxy | Cross-proxy reconnect leaves wrong KV location (unconditional first write). Ordered ownership token + conditional writes. `PlayerLocations.java:68` | proxy-fixes | open |
| 16 | medium | proxy | Lobby routing exceeds soft capacity before trying limbo (§2.3). Filter at soft capacity first. `LobbySelector.java:21` | proxy-fixes | open |
| 17 | medium | operator | Fleet accepts Persistent templates and forces Ephemeral → disposable "persistent" world. Reject invalid kind/persistence combos. `fleet.go:147,203` | hardening-ops | fixed — invalid fleets held with a condition and Warning |
| 18 | medium | operator | `cmp.Or` treats explicit 0 overrides as unset (backup interval/idle/lifetime). Preserve field presence. `template.go:117` | hardening-ops | fixed — explicit zero survives round trips and template merging |
| 19 | medium | game-api | Reentrant `end()` from a PhaseChangeEvent listener emits GameStartEvent after GameEndEvent. Termination supersedes pending start/enter. `DefaultGameSession.java:89`, `PhaseDriver.java:45` | game-api follow-up | fixed — termination supersedes queued gameplay transitions, start and enter |
| 20 | medium | client | Connect responses unbounded in memory. Streaming byte limit. `ConnectTransport.java:96` | hardening-java | fixed: configurable streaming byte limit |
| 21 | medium | paper-core | Scheduler futures never complete if tasks are cancelled on disable. Track + cancel per plugin. `Schedulers.java:35` | hardening-java | fixed: pending futures cancel with their tasks or owning plugin |

## Highest-value missing tests
- Retirement with a periodic backup after the last pre-delete read; final-upload failure; S3 commit + failed annotation patch → assert phase and restored world.
- Fleet scale-down with a player admitted right before drain reaches Paper; cancellation restores advertised slots.
- Admission + broker permissions with distinct game/lobby/proxy identities (rejected spec changes, cross-world creds, assignment publish from a game identity).
- Broker disconnect during assignment; slow lookup followed by /hub; two proxies writing the same player's initial location in reverse order.
- end() from the first in-game phase-change listener (event order); rejected result RPC → durable exactly-once recovery across recycle.
