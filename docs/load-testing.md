# Load testing Nexus

Run these fixtures on disposable infrastructure. The control-plane runner starts embedded JetStream and a loopback-only development control plane, creates a unique PostgreSQL schema, and drops the schema at exit. The Paper runner starts a whitelisted offline server on loopback, creates a disposable world and stops Paper through its console.

## Run the control-plane profiles

```sh
tools/load/run.sh smoke
tools/load/run.sh full
tools/load/run.sh custom -workload matchmaking -servers 500 -players 5000 -workers 16
```

The runner uses `LOAD_DATABASE_URL` if supplied. Otherwise it launches PostgreSQL from `LOAD_POSTGRES_BIN`, the installed PostgreSQL tools, or a compatible archive in `~/.embedded-postgres-go`. Set `LOAD_POSTGRES_ARCHIVE` to select an archive explicitly. The development control plane requires both `--store=postgres` and an explicit `--database-url`. The runner supplies the DSN scoped to its new schema. The chart values supply templates and fleets. The fixture adds synthetic ready servers and signs synthetic workload, proxy and administrator credentials.

Set `LOAD_PREBUILT=1` and `LOAD_BIN_DIR` to run copied `controlplane` and `loadgen` binaries on a machine without Go. `LOAD_CHART` selects the chart values and `LOAD_REPORT_DIR` selects the output directory. Keep `GOMAXPROCS`, worker count and hardware fixed when comparing runs. The optional **Control-plane load smoke** GitHub Actions workflow uses PostgreSQL 18 and uploads reports. The smoke profile verifies behavior with 60 servers and 64 queued players. The full profile tests 500 and 2,000 directory entries, 500 heartbeat publishers, and backlogs of 1,000, 5,000, and 20,000 players.

Each workload reports successful operations per second and nearest-rank p50, p95, p99 and maximum. Result admission is paced at 50/s and includes work queued behind the driver's intended start time. The progression observer polls durable receipt IDs every 25 ms, so its latency includes that sampling interval. Directory paging validates that each server appears exactly once before replaying valid page cursors under concurrency. Heartbeat timings are broker acknowledgments. `heartbeats.queue_view` separately measures a control-plane read that checks readiness against those heartbeats. A presence churn operation is a join, a switch and a delete.

Reports include `metrics.jsonl`, the control plane log and per-second samples of process RSS and CPU from `ps`. CPU samples can briefly exceed 100% because the service uses multiple cores.

The matchmaking fixture fills queues with no advertised seats, then makes capacity available at once. The report distinguishes enqueue RPC time, enqueue-to-assignment including the backlog formation period, and capacity-release-to-assignment. The main queue mix is roughly 12.5% casual singles, 12.5% ranked singles and 75% in four-player Bed Wars parties. This gives 8,750 tickets at 20,000 players, under the 10,000-ticket cap. The driver enqueues singles first, followed by precreated parties. Mode latencies reflect that order. The fixture validates assignment rosters and writes proxy presence and updated seat counts. The leader runs one dispatch pass per second. Each pass aims to serve a quarter of the eligible backlog, with a base limit of 64 and a cap of 512. Set `controlplane.matchmaking.batchSize` and `controlplane.matchmaking.maxBatchSize` to tune the limits. Matchmaking rotates across game, mode, and region queues and gives each queue with capacity one assignment per round. Beacon priority and its wait bound still apply within a queue. Additional control-plane replicas do not share the worker.

## Run a Paper swarm

```sh
./gradlew :tools:bots:installDist :platform:paper-core:shadowJar :games:uhc:shadowJar :lobby:shadowJar :features:cosmetics:shadowJar
tools/bots/swarm.py uhc --players 100 --port 25647 --report tools/bots/build/reports/load/uhc
tools/bots/swarm.py lobby --players 110 --seconds 62 --report tools/bots/build/reports/load/lobby
tools/bots/swarm.py lobby --players 110 --seconds 62 --no-displays --report tools/bots/build/reports/load/lobby-no-displays
```

On the shared Mac mini, acquire `~/e2e.lock` before each large run and release it when the run exits. Copy the prebuilt plugin jars and bot distribution and pass their paths with `--plugins` and `--bots`. You can select cached Paper and its library directory with `--paper` and `--libraries`.

For a split run, pass `--local-bots 50 --port 25647` to the server fixture. Forward the port in one terminal on the laptop and start the second swarm from another terminal after the fixture logs `PAPER READY`.

```sh
ssh -N -L 127.0.0.1:25647:127.0.0.1:25647 mac-mini
tools/bots/build/install/bots/bin/bots swarm --port 25647 --first 51 --bots 50 --mode uhc --seconds 225
```

The bot keeps the protocol state needed for spawn and teleport acknowledgment, basic melee and inventory clicks. It records store screens, companion equips, melee hits and post-Netty-framing TCP payload bytes. This omits TCP/IP and SSH overhead. Paper writes rolling tick times, TPS, RSS, a GC log and a JFR recording. Use `jfr view hot-methods paper.jfr` and `jfr view gc-pauses paper.jfr` with Temurin 25.

The UHC fixture preserves cold scatter and border damage. It shortens grace, meetup and the match limit, and stages approximately a third of the roster in melee range after PvP begins. The remaining players stay at their scatter positions to exercise border damage. This exercises a match from login through its result with scripted activity. The lobby fixture equips a companion through the wardrobe and opens the store for each bot. It uses the standalone store and the bundled display layout.

## Measurements on 2026-12-02

### Control plane

PostgreSQL 18.3 and embedded JetStream on arm64 macOS. The directory, heartbeat, 1,000-player matchmaking, results, and economy profiles ran in short bursts on the shared laptop with `GOMAXPROCS=4`, 16 workers, and the caller on loopback. Build inputs were pinned at `5d96485` plus the explicit development PostgreSQL opt-in. The after runs added the batching patch. Some baseline phases overlapped other workloads on the laptop, especially at 500 servers. The 2,000-server comparison had less host contention.

| Workload | Successful ops/s before → after | p50 / p95 / p99 before → after |
| --- | ---: | --- |
| First page, 500 servers | 198 → 3,622 | 50.62 / 240.97 / 311.41 → 3.81 / 7.73 / 14.46 ms |
| Later pages, 500 servers | 260 → 1,954 | 44.24 / 141.26 / 242.19 → 6.88 / 17.69 / 21.61 ms |
| First page, 2,000 servers | 942 → 3,819 | 16.51 / 23.92 / 27.51 → 3.86 / 6.58 / 7.65 ms |
| Later pages, 2,000 servers | 834 → 2,792 | 18.52 / 28.89 / 35.22 → 5.39 / 8.61 / 10.99 ms |
| Queue view with 500 heartbeat publishers, 2,000 catalog entries | 146 → 1,744 | 93.61 / 198.18 / 305.91 → 8.60 / 14.42 / 18.81 ms |
| Enqueue with 500 live servers | 48 → 1,196 | 260.56 / 720.28 / 896.58 → 11.99 / 21.66 / 28.37 ms |
| Enqueue RPC while building a 1,000-player backlog | 458 → 1,202 | 29.81 / 68.58 / 135.91 → 12.41 / 21.33 / 28.65 ms |

Each 50-server page previously did two extra queries per server for hostnames and members. Both relations now load in two queries per page while retaining sort order, pending domains and visibility behavior. Live matchmaking performed one readiness query per heartbeat and one reservation query per joinable server in the requested fleet. Each check now uses a batched lookup. Supporter ordering reads just the active roster UUIDs from the player index instead of decoding full ticket documents.

| Workload | Successful ops/s | p50 / p95 / p99 |
| --- | ---: | --- |
| Heartbeat burst, 500 servers (middle of three bursts at 2,000 catalog entries by ops/s) | 62,346 | 0.24 / 0.47 / 0.58 ms |
| Presence join/switch/delete, 750 cycles | 11,744 | 1.27 / 2.28 / 2.97 ms |
| Verified result admission, 1,000 at 50/s | 50.0 | 1.70 / 2.87 / 3.76 ms |
| Progression durable ingestion, 1,001 receipts including the warm-up | 50.0 | 24.45 / 35.33 / 49.40 ms |
| Progression leaderboard, warm repeated query | 13,916 | 1.03 / 1.93 / 3.72 ms |
| Economy purchases, 260 new purchases across four hot wallets | 697 | 15.08 / 49.10 / 63.35 ms |
| Economy purchase replays, 750 across the same wallets | 1,907 | 7.10 / 14.60 / 31.35 ms |
| Economy gifts, 750 from a single hot wallet | 258 | 54.11 / 122.73 / 159.77 ms |

The leaderboard profile repeatedly reads one populated leaderboard with a warm cache. It measures read load from viewers of the same board. The results profile uses two unique synthetic players per match, real workload authentication and verified publication, with concurrent stats, economy and progression consumers. Heartbeat and presence bursts were on the same host as JetStream. They establish functional headroom for these payloads under the fixture, with no measurement of cross-node broker latency.

| Queued players | Tickets assigned | Tickets/s after capacity release | Casual enqueue → assignment p50 / p95 / p99 | Ranked enqueue → assignment p50 / p95 / p99 | Fours enqueue → assignment p50 / p95 / p99 |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 1,000 baseline | 439 / 439 | 65.7 | 3.40 / 4.35 / 4.35 s | 2.63 / 4.35 / 5.35 s | 6.08 / 6.77 / 6.79 s |
| 1,000 batched | 439 / 439 | 70.0 | 1.59 / 3.51 / 4.45 s | 1.59 / 3.51 / 3.52 s | 5.39 / 6.32 / 6.32 s |
| 5,000 batched, Mac mini | 2,189 / 2,189 | 63.1 | 11.15 / 19.73 / 20.70 s | 11.16 / 19.74 / 20.70 s | 27.37 / 33.81 / 34.70 s |
| 20,000 batched, Mac mini | 8,750 / 8,750 | 64.1 | 51.98 / 83.99 / 86.60 s | 52.84 / 84.00 / 86.62 s | 113.66 / 134.48 / 136.57 s |

The 1,000-player queue drained in 6.7 s before and 6.3 s after opening capacity. On the Mac mini with `GOMAXPROCS=6`, the 5,000-player and 20,000-player queues drained in 34.7 s and 136.5 s. The 20,000-player enqueue RPC p50/p95/p99 was 24.85/58.57/72.97 ms at 563 requests/s. The 64-ticket tick cap explains why speeding up individual RPCs had a smaller effect on time to drain.

### Adaptive dispatch

Re-ran the 20,000-player profile on the shared arm64 MacBook Pro (11 cores, 18 GiB) with PostgreSQL 18.3, embedded JetStream, `GOMAXPROCS=6`, 500 servers and 16 workers. Each run assigned all 8,750 tickets and validated rosters and seats. Parallel development workloads varied during the runs. Compare capacity-release times separately from enqueue times.

| Dispatch | Tickets assigned | Time to drain | Tickets/s | Casual p95 | Ranked p95 | Fours p95 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Fixed 64-ticket pass | 8,750 | 143.53 s | 61.0 | 80.81 s | 80.80 s | 140.58 s |
| Adaptive batching and queue rotation | 8,750 | 106.35 s | 82.3 | 94.31 s | 94.32 s | 102.65 s |
| Adaptive batching, rotation and ranked opponent scan reuse | 8,750 | 24.35 s | 359.4 | 13.54 s | 13.54 s | 21.37 s |

The middle run logged dispatch deadline retries. Ranked placement had been repeating the same opponent scan for every empty arena of the same capacity. The final run reused the scan within each placement decision and completed without dispatch deadline warnings. The p95 columns measure capacity release to assignment by queue. Enqueue RPC p95 was 189.50 ms in the baseline and 130.26 ms in the final run.

### Paper and lobby

Mac mini, arm64, 24 GB, 8 cores, Temurin 25.0.5.1 and Paper 26.3-273. The server used six active processors and `-Xmx3072m`, view distance six and simulation distance four. The UHC clients split 50 locally and 50 on the laptop through an SSH forward. Both lobby runs kept the client JVM on the Mac mini, adding contention to the server measurement.

| Profile | Players | TPS min. (rolling 1m) | Median / peak 5s average MSPT | Peak sampled tick | Peak RSS | GC pause p95 / max |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Cold UHC through winner | 100 | 19.4 | 14.3 / 26.0 ms | 603.7 ms | 2,176 MiB | 12.94 / 23.85 ms |
| Cold UHC with name-tag fast path | 100 | 19.3 | 14.5 / 30.5 ms | 591.6 ms | 2,177 MiB | 13.42 / 17.70 ms |
| Lobby with displays | 110 | 19.8 | 14.6 / 16.3 ms | 86.0 ms | 1,728 MiB | 12.40 / 17.74 ms |
| Lobby without displays | 110 | 19.4 | 14.7 / 16.0 ms | 86.5 ms | 1,744 MiB | 12.24 / 17.99 ms |

The baseline UHC took 24.2 seconds from start of scatter to completion, then 79.0 seconds to a winner. Both UHC runs recorded 112 melee hits, 128 attacks and two border shrinks. Across both client hosts, the baseline received 206.5 MB and sent 0.76 MB of Minecraft TCP payload. The fast-path run received 224.6 MB and sent 0.75 MB. Counts include login and chunk traffic.

JFR found most CPU samples on the server and Paper chunk worker threads, with chunk generation dominating the hottest methods. A fast path skips formatting and scoreboard lookups for undecorated name tags, with regression coverage for cosmetic colors and preservation of game teams. The second split run reused the baseline plugin jars with only the three affected class files replaced. `NameTags.update` appeared in 12 of 2,080 server-thread execution samples before and 8 of 2,158 after. The profiles showed no whole-match MSPT improvement.

Both lobby runs held 110 store screens open with 110 companions equipped. Across the run, clients received 135.9 MB with displays and 121.3 MB with displays disabled. Steady-state receive rates after the menus opened were 0.528 and 0.481 MiB/s, respectively. The **0.1 ms** median difference in five-second MSPT was smaller than run-to-run noise. Neither JFR recording showed a lobby display update in the sampled stacks. The traffic totals include login and wardrobe activity. Treat the difference as a single-run comparison of the full display configuration and entity mix.

### Staging sizing

| Component or template | Starting point | Evidence and limit |
| --- | --- | --- |
| Control plane | 2 replicas for availability, each with 500m CPU and 256 MiB memory requested, 512 MiB memory limit | The 20,000-player run sampled 109 MiB peak RSS. The 5,000-player run sampled a 199% CPU burst. Leave CPU burst capacity. One leader still owns matchmaking. |
| Lobby | 2 GiB memory limit as a staging target for up to 100 players | The 110-player runs peaked at 1.7 GiB RSS and 800 MiB sampled Java heap. The chart derives a 1.5 GiB Java heap from a 2 GiB limit. Verify the pod under real cgroup limits and managed store traffic. |
| UHC / custom UHC | Keep 3 GiB for the existing 48- and 32-player limits. Pilot 4 GiB with dedicated CPU headroom at 100 players | The split fixture used a 3 GiB heap and 2.13 GiB peak RSS. The largest ticks appeared in the cold start and scatter window. Re-measure with production pregeneration and realistic movement before increasing template player limits. |
| Bridge, FightClub, Murder Mystery and TNT Games | Keep 1 GiB, including their custom and mode variants | Pending template-specific measurements |
| Arcade, Build Battle, Meetup and SkyWars | Keep 1.5 GiB, including their custom variants | Pending template-specific measurements |
| Bed Wars, Duels, Hunger Games, KitPvP and Survival Vanilla | Keep 2 GiB, including their custom variants | Pending template-specific measurements |
| Lifesteal, Prison and Skyblock | Keep 3 GiB | Pending template-specific measurements |

These are bare-process measurements. They exclude Kubernetes networking, the sidecar, cgroup behavior, a production PostgreSQL pool, proxy transfer and real maps. The standalone lobby avoids live economy RPCs and real rotating leaderboard data, and the UHC workload omits a normal mining and building phase. Keep the raw JFR and GC files when comparing profiles.
