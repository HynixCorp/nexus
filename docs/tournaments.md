# Tournaments and seasonal events

Players browse cups in the lobby under **Play → Tournaments** or at `/tournaments` on the dashboard. Each cup has a signup window, then a separate check-in window. The leader registers the current network party for team cups and checks in for the frozen roster. Solo cups accept individual players. Entry is free. Players can follow the bracket and calendar without signing in. Sign-in is required to register or check in.

## Cup rules and match routing

Players with an active supporter entitlement or the network host role can create free community cups. Moderators and senior moderators can run featured cups and fund up to 250 coins of total rewards per cup by default, including the catalog value of any coin-only cosmetics. Admins, owners, and operator credentials can fund higher-value prizes and gem-priced cosmetics. Each funder can create four funded cups per rolling 24 hours by default. A champion prize grants the declared coins and fixed cosmetics to each member of the winning entry. The economy ledger records the funder in the grant reason.

Cup organizers cannot enter their own cup, including as a member of another player's party. At seeding, an account linked to a staff organizer is ineligible, as is a staff entrant registered against a linked account. These checks use moderation’s recent account associations. Staff cannot resolve disputes in a cup they entered or one with a linked entrant. Staff cup creation and rulings are audited. [Minecraft Usage Guidelines](https://www.minecraft.net/en-us/usage-guidelines)

| Game | Tournament modes |
| --- | --- |
| Duels | Casual 1v1 or 2v2. The series uses the configured Duels kit and its rules for each game. |
| The Bridge | Solo, doubles and fours |
| Bed Wars | Solo, doubles and fours |
| SkyWars | Solo, doubles, Insane, Vault and Elytra Start |
| UHC | Solo and Modern |

Ratings come from the active Duels or Bridge ranked queue when available. The team seed uses the mean rating. Equal ratings retain signup order. Unchecked entries drop before seeding.

- Single elimination uses mirrored seeds and explicit byes. The winner of each pairing advances into its fixed position.
- Double elimination plays the upper and lower brackets in stages. The lower-bracket champion must win two finals against the undefeated finalist.
- Swiss pairs by wins, opponent wins and seed. It avoids repeat opponents when its bounded search finds a full pairing and assigns odd-round byes to the lowest-ranked entrant with the fewest prior byes.
- Round robin rotates every entry through every opponent once. A resting entry does not receive a win. Final standings use series wins, opponent wins and seed.

The engine allocates one private, ephemeral minigame server per game in a series using the normal MinecraftServer operation queue and template. Community creators can have one scheduled or running cup and create two cups per rolling 24 hours by default. A shared cluster budget allows 16 private tournament arenas at a time. A leg waits for a slot before starting its provisioning timer. Pending and retiring arenas hold slots until their runtime retires.

Tournament arenas are official workloads, including arenas allocated for community cups. With official moderation enabled they enforce network mutes and support player reports and NexusGuard evidence. The control plane identifies arenas using its managed resource marker and the arena ID recorded in the server spec. [Moderation credentials](moderation.md#credentials)

The leader's two-second scan selects due and running cups, along with cups that have pending deliveries. A cup that stalls for seven days is canceled and any remaining arenas are retired. Completed and canceled cups leave public listings after 30 days, once pending deliveries are settled. Their IDs and staff audit records are retained. The platform checks a fresh heartbeat against the ready catalog address. Velocity routes the exact teams through `nexus.player.assign` and `nexus:assignment`. Paper waits for those side assignments before starting play. Players in a lobby are automatically routed. Participants can rejoin from the bracket or with `/lobby tournaments join CUP_ID MATCH_ID`. Featured matches have up to 12 spectator spots and use `/lobby tournaments join CUP_ID MATCH_ID spectate`. The proxy verifies admission against the private roster and Paper keeps spectators out of play.

Only an authenticated result from the current workload can award a game win. The control plane verifies the server incarnation, mode, exact roster and proxy presence before the tournament records the outcome. The winning side must be unambiguous. Short games can advance the bracket. The shared verified stream credits a played game only when it meets the network floors of 15 seconds and two distinct participants. Forfeits and byes advance only the bracket. Arena identity makes repeated results safe. [Verified result intake](agent.md)

A team absent at the join deadline forfeits against a complete opponent. If neither roster is complete, the series takes a double forfeit. Availability failures, unresolved game timeouts and ambiguous verified outcomes go to staff review. Contestants can dispute the final result or no-show ruling during the review window in the lobby bracket. Advancement and prize delivery wait for that window and any staff ruling. Duplicate winner payouts are rejected by the economy grant key.

## Seasonal schedule

Set `tournaments.events` in Helm, load a JSON array with `NEXUS_TOURNAMENT_EVENT_CONFIG`, or use the API as an admin, owner, or operator. A configured ID inserts once. The API can edit a future event or cancel a future or active event. The defaults allow up to 2× XP for up to seven days. Times are inclusive at the start and exclusive at the end, in UTC. Scheduling, edits and cancellations record the authenticated actor and rules.

```yaml
tournaments:
  enabled: true
  provisionTimeout: 5m
  joinTimeout: 2m
  gameTimeout: 3h
  reviewWindow: 30s
  events:
    - id: winter-weekend
      name: Winter Weekend
      description: Earn double XP and contribute to the shared goal in SkyWars.
      startsAt: "2026-12-18T22:00:00Z"
      endsAt: "2026-12-21T06:00:00Z"
      xpMultiplier: 2
      featuredGame: skywars
      featuredMode: elytra-start
      limitedMode: true
      confirmLimitedMode: true
      lobbyTheme: winter
      communityGoal: "500"
```

- XP and community goals apply to the featured game and mode when set, or all verified games otherwise. Overlapping XP multipliers use the highest value. Progression applies the multiplier before its daily soft cap and still enforces duration and participant floors. A shared goal counts each verified, qualifying game once.
- Add fixed cosmetic product IDs to `catalogProductIds` to gate normal sale and gifting windows for those products and bundles containing them. Configured economy product windows still apply.
- The lobby shows active events on a progress bar and applies the event’s configured `season.themes` decorations and sidebar accent. Banner theme IDs `winter`, `harvest` and `twilight` use blue, yellow and purple. Active modes appear first in their game menus. To gate a dedicated seasonal queue, add `nexus.jcedeno.us/seasonal-mode-only: "true"` to its ServerFleet annotations and confirm `limitedMode` when scheduling. Its queue opens during the union of matching event windows. Regular public queues stay open and assigned games can finish. If every fleet is marked seasonal and all matching windows are closed, the queues stay open. Configure the fleet and game plugin before scheduling its mode.
- Upcoming and active events appear at `/events`. The dashboard shows the browser’s local date and time for each UTC instant.

## Policy settings

| Helm setting under `tournaments` | Environment variable | Default |
| --- | --- | --- |
| `communityActive` | `NEXUS_TOURNAMENT_COMMUNITY_ACTIVE` | 1 |
| `communityDaily` | `NEXUS_TOURNAMENT_COMMUNITY_DAILY` | 2 |
| `fundedDaily` | `NEXUS_TOURNAMENT_FUNDED_DAILY` | 4 |
| `communityPrizeCoins` | `NEXUS_TOURNAMENT_COMMUNITY_PRIZE_COINS` | 250 |
| `maxArenas` | `NEXUS_TOURNAMENT_MAX_ARENAS` | 16 |
| `cupInactivity` | `NEXUS_TOURNAMENT_CUP_INACTIVITY` | 168h |
| `cupRetention` | `NEXUS_TOURNAMENT_CUP_RETENTION` | 720h |
| `maxEventDuration` | `NEXUS_TOURNAMENT_MAX_EVENT_DURATION` | 168h |
| `maxEventXp` | `NEXUS_TOURNAMENT_MAX_EVENT_XP` | 2 |

## Operator API and commands

All methods use `/nexus.v1.TournamentService/`. Public reads are `ListTournaments`, `GetTournament` and `ListSeasonalEvents`. Player and staff methods are `CreateTournament`, `EnterTournament`, `CheckInTournament`, `JoinTournamentMatch`, `DisputeTournamentMatch`, `GetTournamentDispute`, `ResolveTournamentMatch` and `PutSeasonalEvent`. Authenticated dashboard requests derive the actor from the same-origin player session. Managed lobby credentials verify the actor's current proxy location.

With an operator token in `NEXUS_TOKEN`:

```sh
nexusctl tournaments list
nexusctl tournaments create weekend-duels rules.json
nexusctl tournaments get -o json weekend-duels
nexusctl tournaments dispute weekend-duels 1-1
nexusctl tournaments resolve -winner PLAYER_UUID -reason "Verified disconnect" weekend-duels 1-1
nexusctl events list
nexusctl events put event.json
nexusctl events put -confirm-limited-mode event.json
nexusctl events put -cancel winter-weekend
```

`rules.json` and `event.json` use the protobuf JSON representations of `TournamentRules` and `SeasonalEventRules`. A cup takes 2 to 32 entries, an odd best-of from 1 to 9 and, for Swiss, an explicit round count. The CLI takes an optional `-actor` UUID for staff tournament creation and rulings.

A four-player evening cup can use these rules.

```json
{
  "name": "Weekend Duels Cup",
  "game": "duels",
  "mode": "casual",
  "format": "TOURNAMENT_FORMAT_SINGLE_ELIMINATION",
  "bestOf": 1,
  "teamSize": 1,
  "maxEntries": 4,
  "signupOpensAt": "2026-12-19T17:00:00Z",
  "checkInOpensAt": "2026-12-19T19:45:00Z",
  "startsAt": "2026-12-19T20:00:00Z",
  "featured": true,
  "prize": { "coins": "250" }
}
```

| NATS subject | Payload |
| --- | --- |
| `nexus.tournament.round.start` | `TournamentRoundStartedEvent` |
| `nexus.tournament.match.ready` | `TournamentMatchReadyEvent` with in-game join command |
| `nexus.seasonal.event.start`, `nexus.seasonal.event.end` | `SeasonalEventTransition` |

The leader dispatches notifications from persisted work. A broker retry can duplicate a notification. Round, series and game identifiers are stable. Featured match announcements target lobbies and the configured growth Discord webhook. The tournament store has independent `goose_tournaments_version` migrations.

## Verification

The cup fixtures cover all four formats, best-of progression, seeding, byes, no-shows, disputed results, duplicate delivery and the champion grant. Review regressions also cover staff roles and conflicts, concurrent creation and allocation limits, retention, and the shared credit path for short and qualifying results. Calendar tests cross the fall DST transition and cover XP, mode availability, cancellation and progress deduplication. Persistence tests use memory and PostgreSQL when `NEXUS_TEST_POSTGRES_URL` is set.

The Mac mini's Duels fixture launches a single predetermined backend from a static development catalog and drives its ranked queue. A four-player cup needs three private arena allocations across two rounds and an operator to launch them and report readiness. The current Kubernetes-free fixture does not provide that operator. The full real-client cup, including proxy transfer and live Discord delivery, remains unverified.
