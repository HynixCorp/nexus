# Duels

Duels runs up to 16 concurrent arenas on one 32-player Paper server. The `duels-casual` and `duels-ranked` fleets select `game.mode`. Join via `/play duels casual` or `/play duels ranked`. A party leader queues two members for 2v2. Velocity delivers the ticket and complete team roster separately to each member. After both sides arrive, Duels pairs two singles or two full parties from that queue.

| Command | Action |
| --- | --- |
| `/duel <player> [kit] [rounds]` | Send a same-server challenge. The recipient can click **Accept** or use `/duel accept <player>`. Pick a best-of of 1, 3, 5, 7 or 9. |
| `/duel queue` | Join the same-server casual 1v1 queue. |
| `/duel kits` | List kit IDs. |
| `/duel leave` | Leave the local queue, spectating or an active duel. Leaving after combat starts forfeits the match for the player's team. |
| `/spectate <player>` | Follow a duel in its arena. Use `/spectate leave` to return. |
| `/duel inventory <player>` | Inspect a fighter's final inventory, health and remaining potions from your recent duel. The results chat links to the same view. |
| `/duel rematch` | Replay the kit and teams when every fighter agrees. The button appears after the celebration. |
| `/kitlayout <kit>` | Swap hotbar items in a preview, then save the order or choose a saved layout. |
| `/duel rating` | Show the current-season ranked Duels rating and division or placement status when available. |

Only automatic matches formed from ranked network tickets affect rating. Ranked fleets use their fixed kit. Casual queue matches use a featured kit that rotates over a UTC calendar. Direct challenges take the requested kit and all rematches are casual. Friday matches outside the ranked queue use the configured gravity and knockback multipliers and wind charges.

## Kits and rounds

| Kit ID | Rules and gear |
| --- | --- |
| `classic` | Iron sword and armor, fishing rod, bow and arrows |
| `sumo` | Punch opponents off a raised circular platform |
| `boxing` | Win by reaching the hit target with non-damaging punches |
| `bow` | Power bow and arrows with light armor |
| `potion` | NoDebuff with splash healing, pearls, food and diamond equipment |
| `uhc` | Sword, rod, bow, golden apples, lava and water, building |
| `combo` | Zero hurt delay, rapid attack speed and tuned knockback |
| `axe_shield` | Axe, shield and vanilla weapon cooldowns |
| `mace` | Mace, Density and wind charges |
| `crystal` | End crystals, obsidian, glowstone and respawn anchors in an overworld arena |
| `spear` | Diamond spear and a shield. Paper 26.3 build 273 exposes the spear materials. |
| `builder` | Bridge a gap, fight with wool and a sword, and clutch with blocks below the platforms |

The best-of ends at a majority or after the last scheduled round. Equal timeouts may draw a round. At timeout, elimination kits compare survivors then total health and absorption. Sumo and Boxing compare hits. A tied final score is a draw. Teammates may heal each other, while direct friendly fire is disabled. Every new round restores the arena and refills the loadout.

Each result shows landed hits, longest combo against a single opponent, potions used and ranged accuracy for arrows, tridents and wind charges. The inventory viewer holds a copy taken at elimination or when the final round ends. Only the match's fighters and its spectators can open that copy, and it expires by default after two minutes.

## Layout persistence

Managed servers store layouts per player and kit in `duels.kit.<kit>`. Everyone has one writable layout. Players with extra saved kit layouts from an active economy entitlement can browse and use those slots in the editor. Each server connection starts on the first slot. Saving selects that slot for subsequent duels on this connection. Layout changes remain usable on the current server if the save fails, and each duel keeps its starting order across rounds. Standalone servers keep one layout per player and kit in memory.

## Operation

Server settings override the timing, capacity and default-kit settings under `duels.*`. Kit equipment, per-kit hunger, regen, building, cooldown, knockback and match length, and the arena palettes are in `plugins/NexusDuels/config.yml`. Each configured season gives inclusive UTC start, exclusive UTC end and an ordered weekly kit playlist. The weekly calendar playlist handles dates outside those sections.

A reusable void-world grid separates arenas by 384 blocks. The floor and walls are generated from the ruins, foundry and courtyard palettes. The kit chooses a court, Sumo ring, Builder gap or obsidian court. The arena world defaults to a five-chunk view distance and three-chunk simulation distance. Chunk loads are asynchronous and each tick has a shared block-write budget. Reset restores only touched block cells, removes tracked entities and returns the arena to the free list. Movement, damage, projectile impact, block changes and chat are scoped to arena membership. Spectators follow one match. The server continues offering capacity while other matches run.

Cosmetic hooks fire for credited kills, deaths, projectile launches and the winning side's short celebration. Each result uses the game API's stable-ID outbox. Deliveries retry independently while the arena slot recycles. A process loss before acknowledgment can lose an undelivered result.

## Results and progression

Every report contains the fixed fighter UUID/name roster, all members of the winning side, the duration and `game_type=duels`. `mode=ranked` denotes a match formed from ranked tickets. `mode=casual` denotes a casual queue, direct challenge or rematch. A draw carries an empty winner roster.

| Stat key | Per-fighter delta |
| --- | --- |
| `games_played` | 1 per finished best-of |
| `wins` | 1 for winners, 0 otherwise |
| `wins_<kit>` | 1 for a win on that kit |
| `losses_<kit>` | 1 for a loss on that kit |
| `kills` | Credited eliminations across all rounds |
| `deaths` | Eliminations suffered across all rounds |

Draws emit neither kit wins nor kit losses. Forfeits assign the match win and preserve completed combat deltas. Progression derives `current_winstreak` and `best_winstreak` from ordered results for each game and mode. A missing service or rank omits the join message. With the scoped game-server read enabled, players on this backend can read their own private progression profile. Ranked eligibility also depends on the control plane's fleet settings, active season and minimum match duration, which defaults to 15 seconds for Duels.

## Verification

Run `./gradlew :games:duels:build --console=plain` for the MockBukkit tests. They cover arena allocation and dirty-cell reset, concurrent room isolation, kit rules, best-of scoring, challenges, frozen inventory, hotbar permutations and ranked party arrival.

The managed eight-client fixture uses the actual `controlplane` and `agent` binaries, JetStream, Velocity and Paper. Build the two Go binaries into `tools/bots/build/bin` from `services/` with `go build -o ../tools/bots/build/bin/ ./cmd/controlplane ./cmd/agent`. Supply `nats-server` on PATH or in the same directory. On the dedicated test host with the shared E2E lock held, run `python3 tools/bots/duels_fixture.py`. The fixture checks simultaneous matches, actual melee, chat isolation, correct 1v1 and 2v2 winner rosters, final inventory, in-game rating and ingested stats. It writes logs and a report to `tools/bots/build/reports/e2e/duels-8/`.

Per-ticket seat-group capacity is a candidate for a shared platform API. Duels waits for a same-size opponent on the selected backend.
