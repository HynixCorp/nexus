# KitPvP

KitPvP runs as an always-open FFA. The KitPvP NPC and game selector in the lobby open the FFA queue. Players arrive on the elevated deck, choose a kit, and jump down to fight. Each death returns the player to their room's deck with a fresh kit. The server advertises `WAITING` so it remains joinable while players fight. The official chart keeps one `kitpvp-ffa` instance warm and can scale to four, with soft capacity 50 and a hard limit of 60 players per server.

## Play

| Command | Action |
| --- | --- |
| `/kitpvp` | Browse and preview kits or open the arena selector. |
| `/kitpvp kit <kit>` | Equip a kit on the deck. The mixed arena accepts any kit. |
| `/kitpvp arena [main\|classic\|mace\|axe\|bow\|sumo]` | Open the arena selector or enter a room. |
| `/kitpvp spawn` | End the current life and return to the room's deck after the combat tag clears. |
| `/kitpvp style <kit>` | Toggle the earned Gilded weapon name on the deck. |
| `/kitpvp layout <kit> [order\|reset]` | Show or save a hotbar permutation. `102345678` swaps the first two slots. |
| `/kitpvp top` | Show the official lifetime kills leaderboard. |

The mixed arena and five optional style-specific rooms share a dedicated procedural void world. The config supplies the block palettes, cover, room list and deck geometry. Each style room uses the same fixed loadout for everyone. In Sumo, melee delivers knockback and ring-outs end lives. On a fresh life, the deck and a short landing grace period protect both the arriving fighter and their opponent from player damage. The deck can't be re-entered from below during the same life.

Classic, Mace and Wind, Axe and Shield, Bow, and Sumo are available immediately. Credited kills with a kit unlock cosmetic mastery levels at 10, 50 and 150 kills and the optional Gilded appearance at 25. These change the name and colour of the weapon. Equipment, enchantments, consumables and effects come from the same fixed kit definition for all mastery levels. Unlocks use credited kit kills. KitPvP has no purchasing path. Managed hotbar layouts use slot 0 of `kitpvp.kit.<kit>`, and local standalone layouts and mastery use player data.

## Combat and events

The most recent eligible attacker in game-api `HitHistory` receives the kill. Other eligible attackers within the combat window receive an assist. Damage and player wind-charge knockback count as hits. A previous life can't take credit. Leaving within the combat tag counts as a death immediately and sends the player back to a fresh life on reconnect.

An attacker can earn credit against the same victim once per configured cooldown, 10 minutes of server tick time by default. The cooldown covers kills and assists, applies across reconnects on the same backend, and disappears when the backend is replaced. When a kill is on cooldown it gives neither fighter session credit and the victim still loses their streak. Solo environmental deaths affect the local scoreboard. These rules also apply to combat logout.

At 3, 5 and 10 credited kills in a life, the default rewards are a golden apple, wind charges and a mace. A streak of 5 places a bounty. The player who ends it with a credited kill earns two golden apples. These items last for the life and apply outside Sumo. Sumo still records milestone and bounty credit. Kill and death cosmetics play on ordinary eliminations, projectile trails play on launch, and milestones fire the `streak` objective hook.

The mixed arena cycles through the configured events at UTC hour boundaries. Mace Madness supplies a mace and wind charges. Low Gravity applies short levitation pulses. Breeze Storm supplies wind charges and displays gusts. Each life can receive the event's items once per rotation. Unused event supplies expire when the rotation changes.

## Official stats

KitPvP uses NexusCore's [session reporter](../realms.md#reporting-session-stats). Positive combat deltas batch by UTC minute and go through the pod agent to the control plane. Admission requires the opted-in official template and at least 15 continuous seconds of proxy-observed presence in the minute for each credited player. The control plane applies at most one report per player, game and minute across shards. Stats appear after the window closes and the reporter delivers the batch. The default progression rules qualify a session for XP, quests and battle-pass progress at 45 seconds of observed presence. The economy awards five participation coins to a credited player with at least 45 seconds of presence, subject to the shared daily match and session coin cap.

| Stat | Meaning |
| --- | --- |
| `kills` | Credited player kills. |
| `deaths` | Deaths from credited kills, including combat logout. |
| `assists` | Credited contributions by other attackers. |
| `games_played` | Minutes with at least one credited kill, death or assist. |
| `kit_<kit>_kills` | Credited kills while using the kit. |
| `streak_milestones` | Configured streak thresholds reached. |
| `bounties_claimed` | Credited kills that ended a bounty streak. |

The sidebar displays kills, deaths, the current streak, the best streak of the current connection, bounty status, and the active event. The network leaderboard uses the lifetime `kitpvp` stats through ProgressionService and respects profile visibility. A best streak is a maximum, so the reporter sends additive milestone counts for network stats.

## Verification

```sh
./gradlew :games:kitpvp:build
mkdir -p tools/bots/build/bin
(cd services && go build -o ../tools/bots/build/bin/ ./cmd/controlplane ./cmd/agent)
python3 tools/bots/kitpvp_fixture.py
```

The real-client fixture also requires `nats-server` on the path or under `tools/bots/build/bin/`. With the plugin jars already built, use `--built-plugins`. It starts Paper, the real agent, Velocity, JetStream and a temporary control plane, then checks the admitted values through PlayerService. On the Mac mini, take the shared E2E lock before running the fixture.
