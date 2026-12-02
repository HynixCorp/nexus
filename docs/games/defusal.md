# Defusal

Defusal is a round-based team game for up to ten players. Ember opens as the attacking team and Tide defends. Teams keep their members and scores when they swap sides. The first team to seven round wins takes the match by default.

Breakwater Depot is generated as a copper-and-tuff shipping hall. The center and outer lanes have separate cover and approach angles. Orange floor tiles mark site A and cyan tiles mark site B.

## Play

- Buy equipment with `/defusal buy`. Each round starts with a free Rivet crossbow. The Reed bow and Sounder trident are weapon upgrades. The shop also carries Deck Armor, Concussion, Smoke, Flash and the defenders' Defuse Kit.
- Right-click the equipped weapon to fire. Shots use the current aim, spread and recoil. Cover and living players block shots. Teammates cannot take weapon damage. Swap hands, drop the held equipment, or use `/defusal reload` to reload. The reserve supply is unlimited.
- Bring the Signal Charge to either site and right-click it or use `/defusal objective`. A fallen carrier drops the charge for another living attacker to recover.
- Defenders can use `/defusal objective` at the planted site. Right-clicking a Defuse Kit there starts the shorter defuse. Movement away from the starting position, damage and grenade effects interrupt the interaction.
- Before a plant, eliminating the other team wins the round. Unplanted timeouts favor the defenders. After a plant, surviving defenders must defuse before the fuse expires even if every attacker is eliminated.
- Eliminated players follow a living teammate or wait in the lobby. Use `/defusal spectate NAME` to select a teammate and `/defusal autospectate off` to select manually. With game-server preference access, slot 0 in `defusal.spectator` stores `auto` or `manual`. Standalone servers remember the setting for the current process.

Concussion uses a wind-charge model and applies a short slowdown and push. Smoke uses particles and a display cloud. Flash applies blindness when a player faces the burst within its effective range. Round equipment and active grenades reset after each round. Credits carry across rounds, with payouts for wins, consecutive losses, kills and completed objectives. Halftime resets credits and loss streaks. Equipment uses match credits only.

## Queue and hosting

The official `defusal-classic` fleet uses 5v5 and starts when its ten seats are ready. Defusal listens for `nexus:assignment` to keep delivered parties together as balanced team capacity allows. Players can also form teams before play with the platform team commands.

Create an invite-only game with the `defusal-custom` template. The owner or a player with `nexus.defusal.host` can request a start with `/defusal host start` or stop the countdown with `/defusal host cancel`. At least two eligible players must be present by default. The template exposes team size, the win target and the side-swap round.

Configure `teams.size` and `game.min-players` for a smaller roster. Other settings live under `defusal.*` in the packaged [config](../../games/defusal/src/main/resources/config.yml). These cover per-phase timers, weapons, grenade effects and credits. Server settings can override these values. `defusal.competitive` publishes a status flag for future use. Matches currently report `classic` and use casual progression.

## Results

One platform result is issued per match. The network's signed result consumers handle eligible economy and progression credit. Defusal publishes these stat deltas.

| Stat | Increment |
| --- | --- |
| `games_played` | One for each player who started the match |
| `wins`, `losses` | One per player on the winning or losing roster, respectively |
| `rounds_won` | One per player on the round-winning roster |
| `kills`, `deaths`, `assists` | Combat credits per round using the shared hit history |
| `plants`, `defuses` | One for each completed interaction |
| `headshots` | One per lethal headshot |
| `damage_dealt` | Whole health points recorded by the platform |

Defusal calls the cosmetic hooks for kills, deaths, grenade projectiles, victory and `plant` and `defuse` objectives. NexusCore composes player identity and renders network chat and tab-list names.

## Verification

Run `./gradlew :games:defusal:build --console=plain`. On the real-client host, run `python3 tools/bots/local.py defusal --built-plugins`. The two-client scenario checks a purchase, an interrupted plant, a completed plant and kit defuse, halftime, a hitscan elimination, the winner and clean recycle.
