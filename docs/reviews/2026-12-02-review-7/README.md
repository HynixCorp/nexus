# Review 7: production readiness (2026-12-02, from 4b8c9d47)

Eleven reviewers, one per area, each reviewed its area for production readiness and fixed what it found, with a regression test for every fix. All eleven stopped after about 15 minutes, when their model quota ran out, so this pass is partial.

- 23 fixes were committed by the reviewers.
- 12 fixes were left half-finished in the working tree. The integrator completed them, verified each against its tests, and committed them separately.
- The per-area files in this directory hold the notes each reviewer started; most stop before their findings table. The table below is the complete list.

## Fixes

| Area | Commit | Fix |
|---|---|---|
| control plane | 4645eea7 | Server-management, party and queue RPCs now verify the lobby actor is present, like hosting and web sign-in already did |
| control plane | d2fc26f5 | Match results with `wins` or `games_played` above 1, or counters near int64 limits, are rejected at admission |
| control plane | bcabd51e | NATS grant versions include the effective permissions, so a server that loses moderation or hosting scope is disconnected and gets a new grant |
| control plane | c60e73a1 | Joining or leaving a party cancels queued solo tickets, and is refused while a match assignment is in flight |
| control plane | 74b4da19 | Logins resolve from current membership instead of a replica's host cache, so revoked members are refused on every replica |
| control plane | 54c01d91 | Snapshot cleanup waits until no live world references the prefix through its spec, template or last snapshot |
| control plane | 9b099c1c | Deleting a just-woken world keeps the owner's hosting slot until the conditional delete fences the wake |
| control plane | 9cc2722c | Help and parse-error output no longer print broker and S3 endpoint URLs read from the environment, which can contain credentials |
| economy | 34060c16 | Paid supporter invoices that arrive after renewal credit gems in their own billing month |
| economy | fe958b14 | A player who leaves Stripe's page can retry the same rank: the reserved order and link are reused instead of "unavailable" for two hours |
| billing | 56cd21bc | A `refund.failed` event now triggers reconciliation, so gems clawed back for a refund that failed are restored |
| growth | 0a5a0cab | Queued purchase announcements check the player's current Discord consent before posting |
| social | dd203259 | Guild join requests accept the guild's canonical ID |
| social | 26c5d88f | A blocked sender gets the same DM error whether the blocker is online or not |
| agent | b31fc8dc | Directories count toward snapshot extraction entry limits, so the writer can't publish an archive restore would refuse |
| autoscaler | 93bd97a8 | Nodes with no free pod slots no longer count as capacity |
| nexusctl | e18e302d | `servers delete`, `growth delete-player-data`, `progression reset`, `remove-best-stat` and `season end` require `-confirm` |
| client | c8ad32d0 | At most 1024 outstanding RPCs per transport, failing fast with `resource_exhausted`, and I/O on a bounded pool |
| proxy | a19d1d72 | A party ticket that the matchmaker reassigns to a new server is followed; an explicit hub choice still wins |
| survival | 551026f2 | Settings writes are part of the online snapshot barrier |
| lobby | 0deb6550 | A party's ticket reappears after the matchmaker returns it to the queue |
| lobby | 77c38862 | Profile and hosting action hints are localized |
| cosmetics | a7f0b38a | Wardrobe offers link to the existing product page route |
| cosmetics | e5a7f088 | A visibility toggle made before the join-time read finishes is kept and saved |
| guard | 42d6e13d | Game-granted exemptions also cover motion checks against a target |
| UHC | a9f0bdd3 | One-player runs and failures after scatter no longer publish a win or a draw |
| Duels | cbc8f13d | Knockback deaths credit the incoming attacker |
| Meetup | 9c653951 | No result when the opponent leaves before scatter release or scatter times out |
| Arcade | f32c7408 | An internal round failure recycles the server instead of publishing a draw |
| Races | fedc7d78 | Per-mode floors (2/6/4/8 s) keep implausible times out of personal bests and `best_time_ms` |
| SkyBlock, Prison, Lifesteal | 8f63c0ae, ab5370e8, 2bab559d | Current-schema ledgers with missing fields are refused instead of loading as empty |
| Lifesteal | cef74bde | Using a heart commits the inventory and the heart gain together through the escrow |
| chart | 8a7192a2 | The Helm test pod and MinIO job have resource budgets; CI checks every explicit pod spec |

## Verification

- **Go:** all 22 packages pass against PostgreSQL 18. golangci-lint finds 0 issues with `.github/golangci.yml`.
- **JVM:** `./gradlew build pluginJars` passes 689 tests with 0 failures and builds all 28 plugin jars.
- **Chart:** strict lint passes for default, dev and prod values, and every explicit pod spec has a resource budget.
- **Real clients:** the release suite passed 45 of 47 runs on the arm64 Mac. Both failures came from the test fixtures:
  - Races fixtures finished courses faster than the new personal-best floors (1f375df7).
  - SkyBlock's island rescan outlasted a fixed scenario pause (ab669193).
- **Reruns after the fixture fixes:** all four Races modes passed, and SkyBlock passed 4 of 4 runs.
- **Integrator changes:**
  - one existing test that reported six wins in a single match now reports one (f9cda4a8);
  - the client RPC cap was raised from 128 to 1024 so a full lobby rejoining after a restart stays under it.

## Upgrade notes

- **NATS reconnect:** the first control plane running bcabd51e computes new grant versions, so the revoker reconnects every workload's NATS connection once. Clients reconnect automatically.
- **Scripts:** anything that calls the five destructive `nexusctl` commands must add `-confirm`.

## Open findings, not fixed

- **moderation:** issued Paper workloads can look up active punishments for players who aren't on that server, and can file reports attributed to absent players. These lookups should require the player to be on the calling workload (`PlayerOnWorkload`), as other game-server reads do.
- **Areas not covered:** the reviewers stopped before covering most of their areas. They reported no findings yet for operator reconcile, Helm network policies and alerts, the web dashboard, or Bed Wars, Build Battle, Murder Mystery, TNT Games, Defusal, KitPvP, Walls, CTW, Pillars and Wool Battle. Review those areas next.
