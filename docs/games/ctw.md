# Capture the Wool

Two teams raid each other's wool rooms on **Twin Strands**, a mirrored pair of headlands with three bridges. West guards red and orange. East guards blue and cyan. Hit or use the wool block inside an enemy room to take it. A carrier glows and holds one objective in hotbar slot nine. Return to your own monument and place it on the gold socket beside the matching colour.

| Mode | Wools to capture | Default time limit |
| --- | ---: | ---: |
| Classic | 2 | 15 minutes |
| Blitz | 1 | 5 minutes |

Taking every enemy colour wins immediately. At time, captures decide first, then team kills. An exact tie is a draw. A team forfeits when all its members leave and their reconnect grace expires.

## Defence and traversal

- A dropped wool is a glowing item. An attacker can pick it up, and a defender who touches it sends it home. Dropping, dying or disconnecting releases a carried wool. A ground item returns after 20 seconds or on falling into the void.
- The defending team receives a warning when a raider approaches an occupied room. Alerts for each room have an eight-second cooldown.
- Copper doors cover the ground entrances. Roof trapdoors provide a second approach. Copper bulb pads on the centre bridge launch players toward midfield. The chiseled tuff breeze vents lift players vertically on the outer bridges. Wind charges are also part of both kits.
- Respawn takes four seconds. Each team's spawn protects its defenders from damage and prevents them from attacking from cover. Players can build up to ten blocks above the deck outside the protected rooms, sockets and spawns. Only player-built blocks can be broken.
- Both kits are free. Use `/ctw kit runner` for a sword or `/ctw kit vault` for a mace and crossbow. Both include a pickaxe, food, blocks and wind charges. A selection takes effect on the next spawn. Managed servers store the selection in player preference `ctw.kit`, slot 0, as UTF-8 text.

## Queues and hosting

Official queues are `ctw-classic` and `ctw-blitz`. Both support up to eight players per side, with a two-player minimum. The pregame draft groups confirmed recipients of the same queue ticket and manual teammates, seats two opposing sides within capacity, and balances sizes when multiple arrangements preserve the same number of teammate pairs.

Choose **Custom Capture the Wool** in the host creation flow. This Plus template defaults to Private. Choose Classic or Blitz and invite members through the hosted server's access controls. With at least two entrants, the owner or a player with `nexus.ctw.host` can use `/ctw host start` and `/ctw host cancel`.

## Results and settings

CTW submits a Game API match result under `game_type=ctw` with the selected mode. The platform applies its normal reward eligibility and deduplication rules. The private template uses the default custom-game reward policy.

| Stat delta | When counted |
| --- | --- |
| `games_played` | Once for each starter |
| `wins`, `losses` | Members of the winning or losing side, respectively. A draw awards neither. |
| `kills`, `deaths` | Credited opponent kills and lives lost, including framework disconnect eliminations |
| `wools_picked_up` | Enemy wool taken from a room or recovered from the ground |
| `wools_captured` | A carried wool placed on its matching friendly socket |
| `carrier_kills` | Credited kills against a player carrying an objective at death |

The plugin invokes the platform's projectile, death, kill, victory and `objective("wool")` cosmetics hooks. Team gameplay uses framework teams and the network identity renderer. The game does not issue currency or XP directly.

See [config.yml](../../games/ctw/src/main/resources/config.yml) for timers, protection, alerts, pad strength and kit defaults. Standard server settings override the YAML values. The two match limits are `ctw.classic.seconds` and `ctw.blitz.seconds`.

## Verification

Run `./gradlew :games:ctw:build` for the module and MockBukkit match tests. Run `python3 tools/bots/local.py ctw --built-plugins` after building the CTW and core shadow jars. The fixture uses two protocol clients in a hosted Blitz match. It stages travel to the wool room and monument. The owner selects a kit, starts the match, takes the wool with a dig packet and places it with a block-use packet. Both the victory announcement and backend shutdown are checked.
