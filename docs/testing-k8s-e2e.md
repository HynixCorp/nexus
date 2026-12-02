# Kubernetes lifecycle E2E

Use Docker Desktop on Apple Silicon with Java 25, Go 1.27, k3d, Helm, kubectl, OpenSSL, curl, jq, Python 3 and `uuidgen`. Leave TCP 25565 free on loopback. Nexus accepts the Minecraft server EULA when the agent prepares the game pods.

Start a fresh suite from the repository root. The wrapper tears down the stack on success, failure or interruption.

```sh
tests/e2e/all.sh
```

For interactive diagnosis, `tests/e2e/up.sh` builds the images and installs the release, `tests/e2e/run.sh` runs the scenarios, and `tests/e2e/down.sh` tears down the fixture. `tests/e2e/bot.sh` can rerun the lobby join alone while the lobby fleet is warm. Use a fresh cluster to rerun the full suite because the payout assertions refer to its recorded results and balances.

If Docker's automatic bridge pools are full, choose a subnet unused by Docker, the host and Kubernetes. A manual `up.sh` retains its images for retry with `--reuse-images`.

```sh
NEXUS_E2E_SUBNET=10.126.42.0/24 tests/e2e/up.sh --reuse-images
```

The harness builds the repository's arm64 control-plane, operator, Paper, Velocity and MinIO images. It installs the development chart with [fixture values](../tests/e2e/values-e2e.yaml), PostgreSQL, per-server NATS credentials and per-world MinIO credentials. Only the lobby and FightClub fleets are enabled. The foreground game servers use [flat worlds](../tests/e2e/world.yaml) to contain tick and memory pressure. The agent supplies its normal whitelist defaults, and `proxy.onlineMode: false` allows local protocol clients through the standard Velocity entrypoint.

### Resource budget

The harness waits for the host's one-minute load to reach 14 or lower before building images or creating the cluster. It checks for at least 12 GiB of free host disk before each disk-heavy step. The image import streams directly into the single k3s node. Leave headroom above the floor for cold builds and unpacked images. Runs 4 and 5 used up to 8 GiB of additional host disk with the tools-node import.

Reserve 4.25 GiB of available Docker VM memory. The single k3s node container has a 3.25 GiB cap. Its control plane includes two replicas to answer per-server broker logins. Velocity's heap is 160 MiB. The lobby, FightClub, Duels and host-world containers use 896 MiB each. SkyBlock uses 1024 MiB. The suite runs one Paper server at a time except for the queued FightClub match and the cup arena provision, when a lobby shares the node. These caps are fixture values. The image build uses a private 2500 MiB BuildKit instance and deletes its cache after the image tags are loaded.

The wrapper deletes the owned k3d cluster, its tagged Nexus images, the dedicated BuildKit instance and its cache, and the local fixture credentials. Run logs, harness and bot reports, MinIO receipts, Kubernetes traces and diagnostics stay under ignored `tests/e2e/run/`.

### Scenarios

| Scenario | Assertions |
| --- | --- |
| Helm endpoint hook | Run `helm test nexus` from inside the cluster's release context. The probe pod checks the control-plane readiness and operator and proxy metrics endpoints. |
| A Platform and fleets | CRDs established, control plane and operator ready, and the server and player JetStream KV buckets present. Each of the lobby and FightClub fleets reaches one Ready, joinable replica. |
| B Survival boot and host route | Create a public world via `nexusctl`, update its MOTD, write a marker to `/data` and check the dedicated hostname using ResolveHost and a Minecraft status ping through Velocity. |
| C Idle retirement | Let the 120-second idle timer fire. Watch Hibernating and Hibernated, compare the final receipt's retiring pod UID and retirement ID, hash and size, and check `RetirementConfirmed=True` for the current generation with the pod gone. |
| D Wake and restore | Status-ping the dedicated hostname. Check that a new pod UID restores the marker and serves the same MOTD. The optional `NEXUS_E2E_WAKE=api` exercises `servers start`. |
| H Hosting v2 | Select the bundled PatPat release for the hosted world, pin a manual restore point and verify that the reboot activated the catalog digest and enabled the plugin. Change the marker, restore the point and verify the original marker and the activation job ID. Both hosting jobs must retire the old pod with a matching final receipt and confirmation for its generation. |
| D2 Delete and purge | Delete the world, wait for the MinecraftServer and pod to disappear and the cleanup record to reach `done`, then verify that MinIO lists no object versions under the world's prefix. |
| E Lobby backfill | Delete the lobby's MinecraftServer, then check for a Ready, joinable replacement with a different server ID and pod UID. |
| F Join through Velocity | Join the public edge as a protocol client and confirm the lobby sidebar and the managed identity reported by `/nexus info`. |
| I Verified fleet match | Queue two clients into official FightClub. Let the final run to the timer so it clears the reward floor. Verify the result, progression board and one journal posting for each linked wallet (35 coins for the winner, 15 for the other entrant). |
| J Two-player tournament | Open a solo Duels cup, enter and check in both identities, and verify its private arena, roster and Ready pod. Observe its retirement after the no-show deadline. This scenario covers provisioning and retirement. |
| K Helm upgrade | Retag the existing image contents, roll Helm with the changed tag and confirm new control-plane and proxy revisions while keeping the lobby pod. Observe the original client's connection and verify a fresh lobby join after rollout. The test records the exact client error if the connection closes during the rollout. |
| G Official SkyBlock and session result | [Enable the realm declaratively](../tests/e2e/values-realms.yaml), join through its hostname, create an island and place blocks. Verify an online backup commit from the occupied pod, a signed session receipt and corresponding progression and wallet updates. Stop and restart the realm, then verify a new pod UID, the restored marker and the same island owner on rejoin. |

The runner reports PASS or FAIL for each attempted scenario. It stops when a failed prerequisite would prevent a later scenario from running within the node's budget.

## Run 6 · 2026-12-02

The full-suite command exited during preflight. Verbatim output:

```text
Fewer than 12 GiB available. Stopping before a disk-heavy step.
No E2E stack owned by this checkout.
```

The host showed about 7.1 GiB free disk and a one-minute load of 51.81 shortly before the attempt. Docker Desktop reported 8,319,373,312 bytes of VM memory and 11 CPUs. The Go build cache occupied 2.8 GiB with other Go builds active, so clearing it alone would still have left less than 12 GiB. All cluster scenarios remain pending for this run. No cluster, images, builder or fixture credentials were created.

## Run 7 · 2026-12-02

After the active Go builds finished, `go clean -cache` raised free disk from 10,181,124 KiB to 13,562,376 KiB. The suite retried with the previous run's Docker subnet. It exited while waiting for load to subside, after free disk again crossed the floor. Verbatim preflight output:

```text
Docker VM memory: 8319373312 bytes. k3s node cap: 3328 MiB.
Waiting for one-minute host load to fall below 14: { 22.28 33.21 23.62 }
Waiting for one-minute host load to fall below 14: { 16.78 31.25 23.14 }
Waiting for one-minute host load to fall below 14: { 14.10 29.71 22.77 }
Waiting for one-minute host load to fall below 14: { 22.30 30.40 23.17 }
Waiting for one-minute host load to fall below 14: { 49.39 35.95 25.33 }
Fewer than 12 GiB available. Stopping before a disk-heavy step.
```

All cluster scenarios remain pending. Teardown removed the fixture state. The k3d cluster list and the Docker image list for Nexus E2E tags were empty. The complete output is in `tests/e2e/run/run7-suite.log`.

## Run 8 · 2026-12-02

The run started at `e96ed9e9`. All five arm64 images built and k3d created the node. During the build, inspection found that the Paper Dockerfile's ignore file excluded the platform packages named by its `COPY` instruction. Commit `6571d4e9` corrected the build context before Paper started its build. The agent stage and full Paper image then built from the repository Dockerfile.

Editing `up.sh` while the process was still reading it interrupted the install. Verbatim output:

```text
/Users/jcedeno/.t3/scratch/2026-12-01-can-you-start-a-project-40eeeff2/tests/e2e/up.sh: line 172: unexpected EOF while looking for matching `"'
Run up.sh before run.sh.
```

All cluster scenarios remain pending for run 8. Teardown deleted the cluster and five image tags. The dedicated builder had already been removed to reclaim its cache before import. The complete output is in `tests/e2e/run/run8-suite.log`.

## Run 9 · 2026-12-02

The five images built at `fd90950d` and imported into k3s v1.35.10 on the 3.25 GiB node. Helm installed the release with per-server NATS and hosted storage credentials. The base chart gave the initial lobby a 2 GiB cap and `-Xmx1536m` through explicit resource requests and limits. Commit `c44c6d13` set both fixture values to 896 MiB. A pre-scenario Helm upgrade applied them, and the replacement lobby logged `-Xmx640m`.

| Scenario | Outcome |
| --- | --- |
| Helm endpoint hook | Passed in 4 seconds. |
| A | Passed. Verified both KV buckets and one Ready replica of each fleet. |
| B | Passed. `srv-zwe32d1115hy4k6btc24vbpz3m` reached Ready in 23 seconds and served the MOTD at `e2e-survival-73efc4f4.play.localhost`. |
| C | Harness failed after observing Hibernated at 129 seconds. MinIO returned both the archive and its matching metadata sidecar from `mc stat`. The archive contained 166,541 bytes, the independent SHA-256 matched `latest.json` and the CR, and the API recorded `RetirementConfirmed=True` for generation 2. |
| D | Passed. Velocity's status ping woke the world, and a new pod restored the marker and MOTD in 15 seconds. |
| H | Harness failed before issuing any hosting RPC. The owner UUID fell out of scope after creation. |
| D2 | Passed. The world disappeared, the cleanup worker marked it done and MinIO listed no remaining versions. |
| E | Passed. The lobby backfilled in 24 seconds. |
| F | Passed on the first connection. The bot saw the sidebar and a managed lobby identity through the unmodified Velocity entrypoint. |
| I | The second client hit Velocity's login throttle before the match. |
| J | Passed. Cup `e2e-debdf9fa` provisioned `cup-e2e-debdf9fa-1-1-1` with both entrants, then retired it after the no-show deadline. |
| K | Both deployments rolled and the original lobby pod survived. Velocity closed the live connection about 7 seconds into the witness pause. A report-parser error prevented the reconnect assertion. |
| G | Passed in 198 seconds. Declarative realm `srv-t8cs3xgeqqp711wwgqps1vf7eg` committed a 726,315-byte periodic archive while its bot was connected. The session populated the SkyBlock progression board and produced one 7-coin journal entry. The realm recovered its marker in a new pod, and the bot rejoined as Island #1's owner. |

Failure excerpts from `run9-scenarios.log`:

```text
FAIL C idle hibernation, final receipt and pod removal (126s)
/Users/jcedeno/.t3/scratch/2026-12-01-can-you-start-a-project-40eeeff2/tests/e2e/hosting.sh: line 7: actor: unbound variable
FAIL H install catalog plugin and restore a pinned world backup (0s)
NexusBot02 disconnected: You are logging in too fast, try again later.
FAIL I fleet match reaches progression and pays each wallet once (28s)
jq: error (at /Users/jcedeno/.t3/scratch/2026-12-01-can-you-start-a-project-40eeeff2/tests/e2e/run/upgrade-bot.json:37): Cannot iterate over null (null)
NexusBot01 disconnected: Proxy shutting down.
FAIL K Helm image tag upgrade and client continuity (25s)
```

Commit `7e4f20a7` fixed archive selection and owner scope and spaced the same-IP logins by five seconds. Commit `bf59e8d7` corrected the bot report parser and let the next scenario proceed after the last pod disappears and any retained fleet resource confirms retirement.

The single cluster was deleted before the next replay. The existing image tags were retained for that replay.

## Run 10 · 2026-12-02

The fresh cluster reused the five images built at `fd90950d`. It imported them directly, installed the fixture with the explicit lobby memory cap and reached a warm lobby in 88 seconds. The harness included the fixes through `bf59e8d7`.

| Scenario | Outcome |
| --- | --- |
| Helm endpoint hook | PASS in 4 seconds. |
| A | PASS in 75 seconds. Both KV buckets and both warm fleets verified. The settled serial fleet pauses took 23 seconds each. |
| B | PASS. `srv-g48zef4c124yq7nvmn6ftj1y90` reached Ready in 22 seconds. ResolveHost and Velocity both served the MOTD. |
| C | PASS. Idle hibernation took 127 seconds after Ready. The 164,031-byte archive matched the final receipt, original pod, retirement ID, CR reference and archive digest. |
| D | PASS. Ping wake reached a Ready replacement pod in 14 seconds with the original marker. |
| H | PASS in 68 seconds. Paper logged `[PatPatPlugin] Enabling PatPatPlugin v1.2.5+0268419`. Both jobs reached Complete and returned matching retirement receipts. The restore recovered the pinned marker and committed its activation ID. |
| D2 | PASS. The hosted world and all object versions were removed in 11 seconds. |
| E | PASS. The lobby backfilled in 23 seconds. |
| F | PASS. The bot joined on the first attempt and read the managed lobby identity. |
| I | PASS. The 41-second FightClub result `5f294949-a494-4a2d-b541-0fba8a031e98` reached stats and progression. Each wallet received one journal posting, 35 coins to the winner and 15 to the other player. |
| J | PASS. Cup `e2e-a0db9ab0` provisioned `cup-e2e-a0db9ab0-1-1-1` and retired it after the no-show deadline. |
| K | PASS with observed disconnect. The new tag used identical image content. Both deployments rolled, the lobby pod UID stayed the same, and a fresh bot login passed on the first attempt. |
| G | PASS in 211 seconds. Official realm `srv-gt4fr4zp2h0vps6bty8bz2qh6g` committed a 716,486-byte online archive while occupied. The admitted session populated progression and increased the wallet by seven coins with one journal entry. A new pod restored the marker and the bot rejoined as the island owner. |

The rollout witness reported `NexusBot01 disconnected: Proxy shutting down.` about 7.3 seconds into the observation. The full output is in `run10-up.log`, `run10-scenarios.log` and `upgrade-bot.log`.

The suite exited zero after 877 seconds. The k3s cgroup peaked at its 3.25 GiB cap and recorded `oom 0` and `oom_kill 0`. All active pods showed zero restarts in the final sample. Teardown removed the cluster, its volume, all five built image tags and four upgrade tags, the builder cache and the fixture credentials. The ownership selectors were empty after cleanup. See `run10-final-resources.log` and `run10-cleanup.log`.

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
