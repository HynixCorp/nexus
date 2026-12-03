# Progression

## Client contract

Progression uses the unary Connect service in [progression.proto](../proto/nexus/v1/progression.proto). Public profile and leaderboard reads support anonymous callers. The profile contains player identity, network level, lifetime and current-season game counters, unlocked achievement tiers, and ranked badges. Private profiles are visible to their owner and are excluded from public leaderboards. Web sessions derive the actor from the session. Trusted lobby and proxy calls supply the connected player's UUID for personal operations.

| Use | RPC |
| --- | --- |
| Profile and visibility | `GetProgressionProfile`, `SetProgressionPrivacy` |
| Public top entries and authenticated caller rank | `GetProgressionLeaderboard` |
| Course finish from a current lobby workload | `RecordParkourTime` |
| Current daily and weekly assignments, free reroll, and reward claim | `GetQuests`, `RerollQuest`, `ClaimQuest` |
| Free and premium tier progress and rewards | `GetBattlePass`, `ClaimBattlePassReward` |
| Operator season and player management | `StartProgressionSeason`, `EndProgressionSeason`, `GrantProgressionXp`, `ResetProgression` |
| Operator removal of one best-stat score | `RemoveBestStatEntry` |

Periods use UTC calendar days, Monday-start weeks, calendar months, explicit seasons, and all time. UUID breaks score ties. Stat boards require a game and stat key. Winstreak and configured minimum-stat boards also take an optional mode. Rating boards require a game and ranked mode. Level boards are network-wide. A season board defaults to the active season. Personal reward claims are keyed by quest assignment or season/tier/track and can be retried. Premium claims require the matching economy entitlement. The starter season is `season-1`.

Game results carry signed, additive snake_case counters in `MatchResult.stats`. Games document their counters in `docs/games/<game>.md`. New counters flow through aggregates without a migration. Verified results are delivered on `nexus.match.verified.<server-id>` and deduplicated by server and result ID. Modes containing `ranked` signal ranked play.

Subscribe to `nexus.progression.level`, `nexus.progression.quest`, `nexus.progression.achievement`, and `nexus.progression.pass` for binary `ProgressionEvent` notifications. Toasts target the named online player. Readers should recover current state from the RPCs after reconnecting.

## Processing and persistence

The control plane reads match results with the durable `nexus-controlplane-progression` JetStream consumer. Each transaction commits normalized counters, score rows, reward receipts, and notification or grant outbox entries together. The match is acknowledged after commit. PostgreSQL tracks migrations in `goose_progression_version`. The memory store serves disposable development fixtures.

New stat totals, quests, XP and ratings come from the verified stream. Admission requires a live workload token for the reporting MinecraftServer and a compatible ServerTemplate, game and mode. The report must arrive within two minutes of completion, with at least two distinct participants and a duration of 15 seconds to six hours. Every participant must have proxy-recorded presence on the server during the reported interval. Control-plane replicas keep recent arrival and departure intervals from the proxy-written `nexus_players` bucket. After a restart or a KV outage, a result can be rejected if its only evidence was a location that is no longer visible. Progression applies its configured game-specific duration and roster thresholds to XP, quests and ranked changes. The season uses the completion timestamp in UTC.

Minigame templates allow match credit by default. Set the ServerTemplate annotation `nexus.jcedeno.us/match-rewards` to `disabled` to exclude one. Operators can set it to `enabled` to opt CustomGame and credentialed Persistent workloads using that template into casual match credit. Ranked modes require an official Minigame whose configured mode matches the report. Newly ingested results exclude the legacy broker stream and the unverified PlayerService archive. Previously saved stats remain visible.

XP credits come from configured stat weights. The daily soft cap applies per XP rule. XP above the cap still awards the configured percentage. A game can override the default rule, and a mode can override its game's rule. Each completed level step increases the next step by `levelStepXp`. Configured level rewards are queued automatically. Season XP counts toward fixed pass tiers.

Each configured game and the network have one daily and one weekly quest assignment per player. Each comes from its own pool and remains stable for the period. Players can reroll an incomplete assignment once for free when the pool has an alternative. The replacement starts at zero and counts matches reported after the reroll time. Claims are accepted before the quest expires and retries return the saved receipt. Completed pass tiers stay claimable by explicit season ID after the season ends. The economy service delivers claims using deterministic idempotency keys. Claim success means the receipt was saved and delivery can proceed independently.

Achievements evaluate configured thresholds against lifetime counters, including existing totals when a definition is added. The profile shows the highest unlocked tier for each achievement. Profile visibility is enforced when reading the profile and each public board. With `auth.gameServerReads`, a live game workload can read a connected player's private profile by supplying the same target and actor UUID.

### Continuous sessions

Verified session events are eligible for eight days from the end of the reported window. The control-plane leader prunes their receipts and UTC-day play counters after the nine-day deduplication period. Session quest, network XP and pass XP credit requires 45 seconds of proxy-observed presence or the configured game or mode threshold, whichever is higher. Progression accepts one session play per window and eight per player per UTC day across continuous games. Prison play credit comes from qualified mining activity.

## Lower-is-better match stats

Declare game-specific minimum measurements in `progression.config.bestStats`. The bundled configuration declares `races: [best_time_ms]`. Each verified match contributes one accepted measurement per participant and key. Progression retains the smallest observation in each period, both across the game and separately for each reported mode.

Set `progression.config.bestStatMinimums` to a list of rules with `game`, `stat`, `minimum` and an optional `mode`. An exact mode takes precedence over a rule with the mode omitted. The default floor is 1 when neither rule exists. The Races defaults are 2,000 ms for Dropper, 6,000 ms for Deathrun, 4,000 ms for Parkour and 8,000 ms for Boat. The floor applies to newly processed matches. Values below the floor are excluded from both profiles and boards. Each rejected measurement records a `best-stat-flag` document in `progression_documents` with the player, server, result, game, mode, stat, reported value, configured minimum and match time.

Query a stat board with `game_type=races`, `stat_key=best_time_ms` and, for example, `mode=boat`. Omit the mode for a game-wide board. Values are positive milliseconds for Races. Faster scores rank first, UUID breaks ties, and profile privacy and caller rank work as for other stat boards. The profile's lifetime and season maps display the minimum across modes. Declared best stats are excluded from additive quest and XP progress and from the legacy `PlayerService` stats and leaderboards.

## Parkour times

Managed lobbies submit each validated course finish with `RecordParkourTime`. The control plane requires a current server-bound lobby credential and verifies the player's fresh proxy location against the same server. Reports carry a completion timestamp for stable period placement on retry. The control plane accepts reports up to one minute old and up to five seconds ahead of its clock.

Query a stat leaderboard with `game_type=parkour`, `stat_key=best_time_ms` and the course ID in `mode`. Each period keeps the lowest positive elapsed time per player. Values are positive milliseconds, quickest first, with UUID breaking ties. Existing visibility and caller-rank rules apply. The board uses reserved score keys that ordinary match results cannot write, and finishes do not award progression credit. Personal records already in preferences stay available in the lobby. Course leaderboards start with newly reported finishes.

## Winstreaks

Progression derives `current_winstreak` and `best_winstreak` from the participant and winner lists. A winning participant adds one win. A loss or draw resets their current streak. Every match updates the game-wide streak and, when the result names a mode, that mode's independent streak. Game-wide lifetime and season values appear in the profile stat maps. Profiles also include `mode_winstreaks` with lifetime and current-season values. Stat leaderboards accept either key and an optional mode. Calendar and season boards start their streaks at the period boundary.

Match outcomes are ordered by the event's UTC timestamp at microsecond precision, then by the stable deduplication key derived from server and result ID. When an older result arrives, progression recalculates the affected scopes and periods in that order. A late loss can correct the recorded best streak downward. Match retries keep the original outcome. Games should send ordinary additive stat deltas and leave the two derived streak keys to progression.

## Ranked queues and leaderboards

Ranked Duels uses `ranked`. Bridge uses separate `solo-ranked`, `doubles-ranked`, and `fours-ranked` queues. A new season starts each queue at 1200 by default. Elo compares each player with the opposing side of the result and averages the score differences before applying K. A result with no winners is a draw. The first five matches use K=48, followed by K=32. Placement ratings are available to the matchmaker. Division badges and rating boards appear after placements. Each opponent pairing contributes to at most three rated matches per UTC day in a given queue by default. When every opposing pairing is capped, the match leaves both rating and placement progress unchanged. In a team match only uncapped pairings contribute to the Elo change. Set `ranked.pairingsPerDay` to change the cap.

The rating window starts at 100 and increases by 50 every 15 seconds to a maximum of 600. The matchmaker compares the ticket's average rating with existing players and reservations. It waits for a compatible opponent before assigning a ranked ticket to an empty arena. Casual queues use their usual capacity and region rules.

Placed ratings above 1200 decay toward the baseline by 30 per complete inactive week after a 14-day grace period. Current profile and matchmaking reads compute effective ratings immediately. An hourly job refreshes the active season and all-time rating boards. Calendar rating boards use each player's latest placed result in that period. All-time rating uses the latest placed rating across seasons.

Level leaderboards rank by XP earned during the requested period and present the corresponding level on the configured curve. For all time, this is the network level. Equal XP or scores break by UUID. Top queries use an indexed materialized score table and a short cache. Privacy changes, resets and streak corrections invalidate affected cache entries immediately. The optional caller rank counts visible players ahead using the same tie-break.

## Configuration and administration

The [bundled defaults](../services/internal/progression/defaults.json) define XP weights, level curve and rewards, quest pools, achievement tiers, pass tiers, and ranked settings. Override settings with `progression.config` in Helm values or the `NEXUS_PROGRESSION_CONFIG` JSON environment variable. Lists replace bundled lists. Active seasons retain their stored fixed pass tiers when config changes. The first startup creates a 90-day `season-1` beginning at the current UTC midnight. When configuring a later premium pass, add the matching season product to the economy catalog.

An operator can use these commands with an admin bearer token. Supply options before positional arguments.

```sh
nexusctl progression season end -confirm season-1
nexusctl progression season start -name 'Season 2' -starts 2027-03-01T00:00:00Z -ends 2027-06-01T00:00:00Z season-2
nexusctl progression grant-xp -xp 100 -key support-42 -reason 'Event participation' PLAYER_UUID
nexusctl progression reset -confirm -key support-43 -reason 'Requested progression reset' PLAYER_UUID
nexusctl progression remove-best-stat -confirm -mode boat -key support-44 -reason 'Invalid finish confirmed' PLAYER_UUID races best_time_ms
```

Best-stat removal targets the requested player's entry in one board. Omit `-mode` for the game-wide board. Use `-period` to select `all-time` (the default), the current UTC `daily`, `weekly` or `monthly` board, or `season`. Use `-season` to select a specific season. Progression records the operator, resolved board and reason in the audit journal. Reuse the same key on retry to receive the original result. A later verified finish can qualify for that board.

A player reset removes their progression counters, assignments, ratings and score rows. Player identity, visibility, audit records, and reward receipts survive a reset. Retained receipts prevent a reset from paying previously issued economy rewards again. An old match delivered after the reset is ignored for the reset player.

Plugins can use the asynchronous [ProgressionClient](../platform/client/src/main/java/us/jcedeno/nexus/client/progression/ProgressionClient.java). Marshal Bukkit changes from completions onto the server thread.

### Ranked integrity holds

An official ranked result can identify a participant in `MatchResult.review_participant_uuid`. Match admission checks roster membership before signing the result. Progression stores the hold alongside its ordinary match receipt and defers the whole roster's rating and placement changes. Admins and owners can decide holds in the browser on matches they did not play. Confirming requires a higher current staff rank than every participant. An operator credential can decide any hold through `nexusctl` using the server and result IDs from NexusGuard. Review applies once, records the actor and reason, respects participant resets and retains the original UTC day's pairing cap. A cleared result uses ratings at processing time, with the original match season and timestamp. [Guard operations](guard.md)
