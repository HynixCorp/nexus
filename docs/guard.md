# NexusGuard

NexusGuard samples accepted gameplay and direct attack attempts on Paper 26.3. Its default response is a local staff alert and, on a credentialed workload, a private cheating report. The game server continues to decide movement, damage, block changes and inventory actions. Kick and ranked review are separate, opt-in actions.

## Default checks

Each observation must exceed the compensated limit. The buffer counts excess observations per violation-level increment. A clean observation removes one buffer point. Confidence is a configured weight for optional actions, not an estimated probability.

| Check | Measured quantity | Base limit | Buffer | Confidence |
|---|---|---:|---:|---:|
| Speed | Horizontal blocks per server tick, normalized for movement-speed attribute | 0.90 | 4 | .94 |
| Hover | Consecutive client-active ticks stationary vertically in unsupported air | 16 | 4 | .92 |
| Step | Upward blocks in a grounded-to-grounded tick, allowing extra step height | 1.65 | 3 | .93 |
| No-fall | Continuous descent in clear air, with a grounded claim | 3.5 blocks | 3 | .91 |
| Timer | Client tick-end packets per second | 25 | 2 | .94 |
| Reach | Eye distance to nearest point of the latency-expanded target box, above entity interaction range | 0.75 blocks | 3 | .96 |
| Aim | Angle from look direction to nearest point of a player hitbox more than a block away | 110° | 5 | .70 |
| Attack rate | Direct player attack attempts per second | 23 | 2 | .84 |
| Autoclick | Attack rate in windows whose longest and shortest intervals differ by at most 6 ms | 17/s | 3 | .78 |
| Multi-target | Distinct players directly attacked in one server tick | 2 | 4 | .83 |
| Fast break | Ticks missing from 65% of the estimated tool-adjusted break time for a matched dig start and finish | 3 | 3 | .92 |
| Fast place | Accepted block placements per second | 15 | 2 | .82 |
| Scaffold | Underfoot placements per second while moving, facing forward or upward, and standing | 5 | 3 | .72 |
| Nuker | Distinct non-instant blocks broken in one server tick | 3 | 3 | .93 |
| Inventory | Horizontal blocks per tick while providing movement input and clicking an open container | 0.23 | 5 | .72 |
| Grim bridge | One observed public Grim flag | 0.5 | 1 | .80 |

The defaults live in `plugins/NexusGuard/config.yml`. Each check supports `limit`, `buffer`, `confidence`, `enabled` and an optional `budget-micros` override. Rates use non-overlapping windows of at least a second, with wall-clock durations. A buffer expires after a sample gap over three seconds. VL decays by 0.12 per second. A buffered observation at VL 2 alerts staff with `nexus.moderation.reports.notify`. Notifications are limited to one per player per 30 seconds. At VL 6 and confidence at least .90, `actions.kick` can disconnect and `actions.flag-ranked` can mark an official ranked result. Both default to false.

## Timing and mechanics

The effective RTT is the largest of Paper's keep-alive ping, the latest cookie request/response time and time spent awaiting the current probe. Each connection requests its own namespaced cookie every 200 ticks. A timeout ends probing on that connection and starts a fresh observation window after a grace period. No cookie payload is retained. Limits grow by a factor of `1 + RTT / 350 ms`. Reach also expands the box using both players' pings, up to 0.8 blocks.

Sampling stops above 240 ms RTT. A server tick gap above 100 ms, or a client tick-end gap above 100 ms plus ping, starts 40 ticks of recovery. Client tick-end events measure the actual client clock even when the player is stationary. Paper only delivers attack attempts and world changes that reach its event hooks. The measurements cover a subset of client behavior.

Velocity, explosion knockback, damage, flight privileges, vehicles, gliding, riptide, liquids, climbing, powdered snow, jump boost, levitation, slow falling and a held mace give motion checks a 60-tick grace period. Teleports and respawns discard observation windows. Games can register their own grace before applying fireball jumps or mutators. Use a compile-only dependency on `:features:guard` and an optional Paper dependency on NexusGuard with `load: BEFORE` and `join-classpath: true`. Keep code referencing the optional API in a class loaded only when the plugin is available.

```java
var exemptions = Bukkit.getServicesManager().load(GuardExemptions.class);
if (exemptions != null) exemptions.exempt(player.getUniqueId(), durationTicks);
```

Entity access and fixed-size event counters run on the Paper thread. Cookie completions and HTTP run asynchronously. A check exceeding a cumulative 1,500 µs of measurement and scoring in one tick suspends for 200 ticks and logs the check name. Each player's target sets hold eight identities, and logout releases measurement state. Up to 8,192 recent participant flags survive disconnects for a maximum match interval of six hours. An optional Grim 1.3 public flag listener copies player and check identity into a bounded queue. It drains at most 32 entries per tick and preserves Grim's cancellation decision. [Grim event channel](https://github.com/GrimAnticheat/Grim/wiki/Developer-API)

## Staff workflow

1. Helm defaults `auth.moderation.officialServers` to `true` for official game fleets, tournament arenas and realms. Network staff roles and Velocity command authorization are independent of this setting. A report contains the measured value, effective limit, VL, confidence, keep-alive and transaction timing, and server tick. The server log retains the local alert if report submission fails. Staff review the private report through the existing [moderation workflow](moderation.md).
2. With ranked flagging enabled, the result outbox checks its roster and match interval before its first send. One matching participant is enough to hold the whole match's rating. The guard announces the server and result IDs locally and submits them for moderation. The moderation service accepts evidence from official game workloads for targets the proxy currently places on that server. Duplicate suppression and per-server limits may coalesce report notifications. Admission verifies the ranked template, roster and proxy presence. A hold applies only to Elo and placement changes.
3. Admins and owners can decide holds in the dashboard on matches they did not play. Confirming requires outranking every participant. An operator with an admin bearer credential can decide any hold through `nexusctl`. Clearing credits the rating using the original season and pairing day. Confirming excludes the result from rating. Both decisions record the actor, reason and review timestamp. Repeating an authorized decision is idempotent. [Progression](progression.md)

```sh
nexusctl progression review-ranked -reason 'Reviewed movement trace and knockback' SERVER_ID RESULT_ID clear
nexusctl progression review-ranked -reason 'Confirmed by staff review' SERVER_ID RESULT_ID confirm
```

If a report was deduplicated or the pod has recycled, an operator with read access to progression can recover pending review IDs from PostgreSQL.

```sql
SELECT data->>'ServerID' AS server_id, data->>'ResultID' AS result_id, data->>'Flagged' AS participant
FROM progression_documents
WHERE kind = 'rank-review' AND data->>'Decision' = '';
```

## Verification

```sh
./gradlew :features:guard:build :platform:game-api:test
(cd services && go test ./internal/progression ./internal/moderation ./internal/controlplane ./internal/nexusctl)
python3 features/guard/src/test/e2e/run.py fightclub
python3 features/guard/src/test/e2e/run.py duels-8
python3 features/guard/src/test/e2e/run.py bedwars
python3 features/guard/src/test/e2e/timer.py
```

The Mac mini fixtures use prebuilt plugin jars, the installed bot distribution, and native agent/control-plane binaries. Their logs and fixture hashes are under `tools/bots/build/reports/guard`. Normal runs require both measured gameplay and zero buffered violations. The timer fixture connects two clients to an isolated loopback server. One runs an accelerated tick clock. The other walks at ordinary cadence through a levitation effect, a delayed cookie reply and a 700 ms stall. The unit suite replays recorded gameplay measurements and supplies controlled Paper events for motion assists, high latency, stalls, abnormal combat, world and inventory actions. A separate MockBukkit test freezes the ranked flag into an outbox submission.
