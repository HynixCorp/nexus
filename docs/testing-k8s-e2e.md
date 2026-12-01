# Kubernetes lifecycle E2E

Use Docker Desktop on Apple Silicon with at least 6 GiB of free host disk, Java 25, Go 1.27, k3d, Helm, kubectl, OpenSSL, curl, jq, Python 3 and `uuidgen`. The cluster is a single k3s node. Leave TCP 25565 free on loopback. Nexus accepts the Minecraft server EULA when the agent prepares the game pods.

From the repository root:

```sh
brew install k3d helm
tests/e2e/up.sh          # build arm64 images, create k3d, install the chart, wait for a warm lobby
tests/e2e/run.sh         # scenarios A–E
tests/e2e/bot.sh         # optional scenario F: a headless client joins through Velocity
tests/e2e/down.sh        # delete the cluster, this run's images, BuildKit instance and credentials
```

If k3d fails because Docker's default bridge pools are full, choose a subnet unused by Docker, the host and Kubernetes, then retry with the images from the previous attempt. `up.sh` without `--reuse-images` on an existing stack rebuilds every image under the run's tag. It records the replaced image IDs for `down.sh`, restarts the Helm workloads and recreates idle fleet members on the new build.

```sh
NEXUS_E2E_SUBNET=10.126.42.0/24 tests/e2e/up.sh --reuse-images
```

The stack uses arm64 images built from the checkout, the Helm development values plus [E2E overrides](../tests/e2e/values-e2e.yaml), the local Postgres manifest and the chart's authenticated NATS and MinIO. The [world fixture](../tests/e2e/world.yaml) seeds flat worlds with an explicitly open whitelist. The survival template uses a 120-second idle deadline and disables periodic snapshots, so the test can identify the final offline save.

### Memory budget

The fixture is sized for a Docker Desktop VM shared with other projects. In the recorded runs, other containers held about 4.6 GiB of the 7.75 GiB VM, which left roughly 2 GiB for Nexus. k3s plus the platform pods use about 1 GiB, and one Paper server peaks at about 830 MiB. Only one Paper JVM fits at a time. By default `run.sh` is therefore serial. The FightClub fleet is installed paused (`maxReplicas: 0`), and scenario A checks the lobby, pauses it, warms FightClub, then pauses that too. The survival world runs alone and is deleted before the lobby is restored for the backfill check. With about 3 GiB free in the VM, `NEXUS_E2E_SERIAL=0` keeps both fleets warm and adds the two-lobby scale-up/down check.

### Scenarios

| | Assertions |
| --- | --- |
| A | CRDs established. Control-plane `/readyz`, operator `/healthz` and `/readyz`. NATS JetStream reports `KV_nexus_servers` and `KV_nexus_players`. Lobby fleet and FightClub fleet each report one Ready, joinable replica whose pod passes the agent readiness probe. |
| B | Mint an admin token offline with `nexusctl tokens mint`. `nexusctl servers create` a public survival world with a fresh slug, then set its MOTD with `UpdateServer`. Wait for Ready, write a marker into `/data`, run `servers resolve -ping <slug>.play.localhost`, and send a Minecraft status ping with that virtual host to the ServiceLB on `127.0.0.1:25565`. The description must be the display name and MOTD. |
| C | No StopServer call. The operator's idle decision must reach Hibernated via Hibernating, recorded by a `kubectl --watch` trace. MinIO `latest.json` must name the original pod UID, the retirement ID from the trace and `kind=final`, with a `.tar.zst` key, a SHA-256 and a size that match the archive object and `status.lastSnapshot`. The pod must be gone and `RetirementConfirmed=True` for the current generation. |
| D | Status ping the hostname (`NEXUS_E2E_WAKE=api` uses `servers start` instead). Desired state becomes Running, the trace shows Restoring, a new pod UID becomes Ready, `/data/e2e-marker` holds the value written in B, and the Velocity MOTD is back. |
| D2 | `nexusctl servers delete`. The MinecraftServer and pod disappear. |
| E | Delete the Ready lobby's MinecraftServer. A different lobby with a new pod UID becomes Ready and joinable. With `NEXUS_E2E_SERIAL=0`, also scale the buffer to two and back to one. |
| F | `bot.sh` temporarily overrides the proxy command to start from an offline-mode copy of `velocity.toml` and rolls it back on exit. One `tools/bots` client connects to `127.0.0.1:25565`, must receive the `NEXUS / LOBBY` sidebar, and `/nexus info` must report a managed lobby. |

Each scenario prints PASS or FAIL. The runner continues after failures where possible and exits nonzero for any failed assertion. Logs, diagnostics, the phase trace, resource samples, the MinIO receipt and bot reports stay in ignored `tests/e2e/run/`.

## Results · 2026-12-01

Images were built from the `integration` working tree at `8415145`, which includes `f972c77`. The run used Docker Desktop with 11 CPUs and a 7.75 GiB VM shared with other projects, with k3s v1.35.10 on a single node. Run 4 (`run4-*` artifacts) is the reference run. Run 5 (`run5-*`) repeated it with the final committed harness, and every scenario passed again: survival boot 26 s, Hibernated 125 s after Ready, wake 15 s, lobby backfill 14 s. In run 5, F passed on its second attempt. The first connection closed with `disconnect.endOfStream` immediately after the proxy rollout, so `bot.sh` retries up to three times. Runs 2 and 3 used images built before `f972c77` and are cited only where noted.

| Scenario | Result | Evidence |
| --- | --- | --- |
| A platform up | PASS (198 s, mostly serial fleet pauses) | All probes and both KV buckets present. `lobby-vwq9p` Ready, then `fightclub-solo-bmts9` Ready 25 s after the fleet was unpaused. |
| B survival via nexusctl, ResolveHost, MOTD | PASS | `srv-njd7czmw93ykfar89pdqcgcwcm` (128-bit id) at `e2e-survival-c0363315.play.localhost`. ResolveHost returned `SERVER_PHASE_READY` with the MOTD. The status ping through Velocity returned `Nexus E2E Survival c0363315 / Snapshot smoke test c0363315`. |
| C idle hibernation | PASS | Trace: `Ready → Draining → Hibernating → Hibernated` under retirement `451b690e-…`. `latest.json`: `{"pod_uid":"3c37026b-…","retirement_id":"451b690e-…","kind":"final","key":"servers/srv-njd7…/snapshots/2026-12-01T23:07:40.151578677Z.tar.zst","size":178683}`. Pod absent, `RetirementConfirmed=True`. |
| D wake on ping | PASS | Status ping answered `💤 Sleeping — join to wake it up` and set desired Running. Trace: `Pending → Restoring → Starting → Ready`. New pod `97b618ab-…` contains the marker and serves the MOTD. |
| D2 delete | PASS | The world drained, took a final save and terminated in 6.5 s. The cleanup worker later removed every object version under `servers/<id>/` for all three deleted worlds and revoked their MinIO users. |
| E lobby backfill | PASS | `lobby-x7j8z` → `lobby-49dhx` in 24 s. The two-lobby scale check was not run because of the memory budget. |
| F bot through Velocity | PASS with the whitelist workaround | `join` (1 acknowledged spawn), sidebar `NEXUS / LOBBY`, chat `[Nexus] Lobby (lobby-2hp57, lobby, dev) · Managed`. Without the workaround it fails. See the first finding. |

| Timing (run 4 events unless noted) | Value |
| --- | --- |
| `up.sh` cold image build, then cluster and chart | About 6 min of builds, then 14–15 s from chart to warm lobby on a warm cluster |
| Warm Paper pod (lobby/FightClub) creation to Ready | 22–30 s |
| Survival CreateServer to Ready | 51 s in run 4, slowed by a VM OOM event. 15 s and 24 s in runs 3 and 2. |
| Ready to idle decision (configured 120 s) | 120 s. The harness observed Hibernated 128–131 s after Ready. |
| Draining to Hibernated (drain, save, upload, verify, delete) | 9.7 s, of which 1.1 s ran from the save request to pod removal |
| Hibernated to Ready on wake (restore 179 KB archive and boot) | 12.4 s (12 s at the harness). 15 s in run 2. |
| Lobby backfill | 24 s with one JVM. 117 s while a second JVM was running (run 2). |
| Fleet pause (scale-down delay plus drain) | Lobby 85 s, FightClub 84 s with a 15 s delay (189 s with the CRD default of 120 s) |

Resource samples are in `run4-resources.log` and `run5-resources.log`. With a survival world running, the VM had 0.9 GiB available and memory PSI `full` stayed below 3%. A steady single-node k3d server container used 1.5–1.75 GiB with one Paper server. CRI stats were Paper 760–830 MB, MinIO 100–280 MB, Velocity 123 MB, CoreDNS 58 MB, control plane 20–67 MB, Postgres 50 MB, operator 23 MB and NATS 11 MB. Host disk was 19 GiB free before the run, a low of 11 GiB with images imported, and is reported again after teardown in the final report.

## Findings

Ordered by severity. "Fixed" means re-verified on this run.

### Fixed (after this run): managed Paper servers kept Paper's default whitelist and refused every player

Fixed: the agent now forces `white-list=false` and `enforce-whitelist=false` for ephemeral managed servers and defaults them to false on a persistent world's first boot (keeping the owner's later choice); covered by `TestRenderPaperWhitelistDefaults`. The fixture's `white-list=false` workaround can be removed after re-verification.


Through Velocity, the offline bot was routed to `lobby-49dhx` and rejected with `Unable to connect to lobby-49dhx: You are not whitelisted on this server!`. The lobby's `/data/server.properties` contained `white-list=true` and `whitelist.json` was `[]`. To exclude the fixture, the lobby template's `files` were removed and a fresh lobby was created. Paper again generated `white-list=true` with an empty whitelist. The agent forces `online-mode`, `enforce-secure-profile`, port and similar keys, but never `white-list`. NexusCore and the lobby never call `Bukkit.setWhitelist`. Only the survival plugin manages it, through its world option. Online players are not in the file either, so the same denial applies to real logins on lobbies and minigames. Reproduce: remove `white-list=false` from [world.yaml](../tests/e2e/world.yaml), recreate the lobby, run `tests/e2e/bot.sh`. Suggested fix: in `renderProperties`, force `white-list=false` and `enforce-whitelist=false` for managed servers, and let survival enable it at runtime. Add an agent unit test and keep `bot.sh` as the regression check. The E2E fixture sets `white-list=false` as a workaround. [Agent properties](../services/internal/agent/paper_config.go#L91) · [Survival whitelist](../servers/survival/src/main/java/us/jcedeno/nexus/survival/VisitorSafety.java#L97)

### Fixed (after this run): the Paper runtime image did not build at HEAD

Fixed: the agent build stage now also copies `services/internal/platform` (verified by building `./cmd/agent` from exactly the copied directories with `-mod=readonly`). `up.sh`'s patched Dockerfile copy can be dropped.


`docker buildx build -f deploy/docker/paper-runtime/Dockerfile .` fails in the agent stage with `internal/agent/events.go:14:2: cannot find module providing package …/services/internal/platform/workload: import lookup disabled by -mod=readonly`. The build stage copies only `api`, `gen`, `cmd/agent` and `internal/agent`, but the agent now imports `internal/platform/workload` (first in `68ce858`, agent JetStream PubAck). Every Paper image build, including `make dev-k3d` and release, is broken until this is fixed. Suggested fix: add `COPY services/internal/platform ./internal/platform` after the agent copy, or copy `services/` as the services Dockerfile does. Add a CI job that builds the runtime images. `up.sh` builds from a patched private copy of the Dockerfile and prints a WARN while the line is missing. [Dockerfile](../deploy/docker/paper-runtime/Dockerfile#L12) · [Agent import](../services/internal/agent/events.go#L14)

### High (fixed at HEAD by `f972c77`): control plane exited on leader-lease loss and crash-looped

With images built before `f972c77`, any API-server stall longer than the 5 s renew deadline logged `Failed to renew lease … control plane stopped: control-plane workers stopped or lost their leadership lease` and exited 1. Kubelet's restart backoff then kept the only replica down for minutes. In run 3 that meant Velocity's ping fell back to the default MOTD `Nexus`, wake-on-ping could not fire, and scenario D failed. `f972c77` makes `RunLeader` re-campaign. In run 4 the control plane restarted only after a VM-wide OOM kill, and D passed. The lease timings remain aggressive (8 s lease, 5 s renew deadline, 1 s retry, against client-go defaults of 15/10/2 s), so a slow API server still restarts the leader-only workers. Consider the defaults. [Lease timings](../services/cmd/controlplane/main.go#L197) · [RunLeader](../services/internal/controlplane/leader.go#L13)

### Fixed (after this run): Paper heap was 80% of the container limit, which OOM-killed small templates

Fixed: operator (`HeapMB`) and agent now reserve max(256 MiB, 25%) for native memory (1024 MiB → 768 MiB heap, 704 MiB → 448 MiB).


The operator passes `-Xmx` at 80% of `memoryMB` and the agent repeats the calculation. At `memoryMB: 704` (563 MiB heap) every lobby was `OOMKilled` right after `[spark] Starting background profiler`, leaving about 140 MiB for metaspace, code cache, threads, spark and the Go agent in the same cgroup. At 896 MiB, Paper ran at 760–830 MB RSS. The base lobby (1024 MiB) has little margin. Suggested fix: reserve a fixed native budget, for example `heap = limit - max(256 MiB, 25%)`, and reject or warn on templates below about 896 MiB in `validateTemplate`. [Operator flags](../services/internal/operator/pod.go#L101) · [Agent heap](../services/internal/agent/paper.go#L72)

### Fixed (after this run): the Velocity image hard-coded online mode with no chart override

Fixed: chart value `proxy.onlineMode` (default true) sets `NEXUS_VELOCITY_ONLINE_MODE=false` for development; the entrypoint rewrites `online-mode`/`force-key-authentication` and logs a warning. `bot.sh` can use it instead of replacing the container command.


`velocity.toml` sets `online-mode = true` and `force-key-authentication = true`, and the entrypoint copies it only when absent from the ephemeral working directory. No chart value enables a development or offline edge. Headless clients cannot join a local cluster without replacing the container command, as `bot.sh` does. Suggested fix: add an opt-in environment flag or a `proxy.config` ConfigMap mount for development, kept off in production values. [velocity.toml](../deploy/docker/velocity/velocity.toml#L5) · [Entrypoint](../deploy/docker/velocity/entrypoint.sh)

### Low: fleet behavior under failures and scale-to-zero (observations)

- A member whose pod fails is `Failed`, which counts neither as starting nor as joinable. The fleet therefore creates a replacement while the operator also retries the failed member, briefly running two lobbies at `buffer: 1`. Surplus scale-down later corrects this. [planFleet](../services/internal/operator/fleet.go#L62)
- Scale-down selects only joinable members. After `maxReplicas: 0`, a member that is still Starting runs until Ready and then waits `scaleDownDelaySeconds` (CRD default 120 s) before draining. Pausing FightClub took 189 s with the default and 84 s with 15 s.
- DeleteServer of a Ready world performs the full drain and final save before termination. The snapshot is then purged by the cleanup worker. This is correct, but the save is avoidable work on delete.

### Environment: VM-wide OOM kills on a shared Docker Desktop VM (still present, reframed)

The previously documented "cold Paper startup exceeded the budget" was caused by the whole VM running out of memory, not by a container limit. The VM kernel log shows `global_oom` / `CONSTRAINT_NONE` kills of `nexus` (control plane), `nats-server`, `coredns` and Paper `java`. The kernel picks Burstable pods with small requests first (`oom_score_adj` 984–996). Symptoms included API-server TLS handshake timeouts, leader-lease loss in the control plane and operator, probe kills of MinIO and Postgres, and `OOMKilled` on pods using about 10 MB. A Docker image build in the same VM triggered the same kills. With two nodes and two warm Paper JVMs, memory PSI `full` reached 60%. The fixture now uses one node, no metrics-server, one Paper JVM at a time and 896 MiB templates. For production, give the control plane, NATS and the operator requests close to their working set, or Guaranteed QoS, so that a node-level OOM picks game pods first.

### Environment: Docker automatic bridge allocation can fail on a shared workstation (still present)

`k3d cluster create` again failed with `all predefined address pools have been fully subnetted`. `NEXUS_E2E_SUBNET=10.126.42.0/24` worked.

### Fixed: Gradle assembly fails with configuration caching

`./gradlew pluginJars` now reports `Reusing configuration cache … BUILD SUCCESSFUL`. `up.sh` no longer passes `--no-configuration-cache`. [Aggregate task](../build.gradle.kts)

### Fixed: Helm 4 rejected the survival template option

The base `values.yaml` survival option uses `displayName`. `helm template` of the base chart with the development values applied with a server-side dry run against the installed CRDs. [Chart values](../deploy/helm/nexus/values.yaml)

### Fixed: root-owned private build artifacts prevent plugin loading

Under `umask 077`, `build/plugins/*.jar` are now `0644` (Sync task `filePermissions`), and both Dockerfiles copy with `--chmod=0644`. Velocity loaded NexusProxy, which routed by host, and Paper loaded NexusCore and NexusLobby. `up.sh` no longer wraps the jar build in a public umask.

### Fixed: control plane initially exits while NATS starts

No `could not connect to NATS` exits were observed on cold installs. Control-plane restarts in these runs were lease or OOM related. [Control-plane startup](../services/cmd/controlplane/main.go)

### Harness notes

`kubectl get --watch -o go-template` passes output through a tabwriter, so tab separators become spaces. The phase trace uses `|`. When the control plane restarts, its port-forward dies, so CLI and Connect calls reconnect through `control()`.
