# Progression

## Client contract

Progression uses the unary Connect service in [progression.proto](../proto/nexus/v1/progression.proto). Public profile and leaderboard reads support anonymous callers. The profile contains player identity, network level, lifetime and current-season game counters, unlocked achievement tiers, and ranked badges. Private profiles are visible to their owner and are excluded from public leaderboards. Web sessions derive the actor from the session. Trusted lobby and proxy calls supply the connected player's UUID for personal operations.

| Use | RPC |
| --- | --- |
| Profile and visibility | `GetProgressionProfile`, `SetProgressionPrivacy` |
| Public top entries and authenticated caller rank | `GetProgressionLeaderboard` |
| Current daily and weekly assignments, free reroll, and reward claim | `GetQuests`, `RerollQuest`, `ClaimQuest` |
| Free and premium tier progress and rewards | `GetBattlePass`, `ClaimBattlePassReward` |
| Operator season and player management | `StartProgressionSeason`, `EndProgressionSeason`, `GrantProgressionXp`, `ResetProgression` |

Periods use UTC calendar days, Monday-start weeks, calendar months, explicit seasons, and all time. UUID breaks score ties. Stat boards require a game and stat key. Rating boards require a game and ranked mode. Level boards are network-wide. A season board defaults to the active season. Personal reward claims are keyed by quest assignment or season/tier/track and can be retried. Premium claims require the matching economy entitlement. The starter season is `season-1`.

Game results carry signed, additive snake_case counters in `MatchResult.stats`. Games document their counters in `docs/games/<game>.md`. New counters flow through aggregates without a migration. Results are delivered on `nexus.match.result.<server-id>` or the legacy `nexus.match.result` and deduplicated by server and result ID. Modes containing `ranked` signal ranked play.

Subscribe to `nexus.progression.level`, `nexus.progression.quest`, `nexus.progression.achievement`, and `nexus.progression.pass` for binary `ProgressionEvent` notifications. Toasts target the named online player. Readers should recover current state from the RPCs after reconnecting.
