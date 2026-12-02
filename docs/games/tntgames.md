# TNT Games

`nexus-tntgames.jar` runs six solo modes. The `tntgames` ServerTemplate and its six fleets set the game type and select a mode through `game.mode`. Each match starts with at least two entrants and supports up to 24.

| Mode | Rules |
| --- | --- |
| `tntrun` | Keep moving as floor tiles disappear underfoot. Double-tap jump for a second leap. Wind charges give the user a directional boost and start with three uses. Mid-match, a roaming Breeze sends gusts across occupied layers. |
| `tnttag` | TNT holders carry a visible bomb, sprint faster and pass the bomb with a melee hit. The new holder cannot pass it back immediately. All players holding bombs at the deadline explode. The floor resets between bomb rounds, which continue until one survivor remains. Falling also eliminates a runner. |
| `bowspleef` | Aim a flame bow at the floor. Right-click blaze powder to arm a triple shot or a feather to repel nearby opponents. The triple-shot cooldown starts when the bow fires. |
| `spleef` | Remove snow instantly with a diamond shovel. Broken tiles restock snowballs, which push opponents. Powder snow can give way underfoot. |
| `splegg` | Right-click the egg launcher. Eggs remove the floor tile they hit. |
| `pvprun` | Run and double-jump over disappearing floors. Melee hits deal knockback. A fall costs one of three lives and respawns the player on an intact tile if one remains. |

The arena is built in a void world from a configured theme. It has up to six layers, with space to land on the layer below. TNT Run and PvP Run schedule each contacted tile once at its first contact deadline. Crossing a tile seam schedules both touched tiles. Each mode also breaks tiles beneath players who stay within the same small area for too long. In TNT Tag, the game stages survivors above the arena, restores only changed tiles and starts the next round when the floor and roster are ready. Other modes run one round before the framework reports the result and recycles the server.

Eliminated players and late arrivals enter spectator mode and can use `/spec`. Players eliminated on the same game tick share a placement. Players still alive at the time limit share first place with no win if more than one remains. TNT Tag ends through eliminations.

## Configuration

Override `game.mode` and the `tntgames.*` settings in server settings or edit `plugins/NexusTNTGames/config.yml` for standalone play. Tick durations are measured in server ticks, nominally 20 per second.

| Setting | Default or range |
| --- | --- |
| `game.countdown-seconds`, `game.disconnect-grace-seconds` | 8 seconds each |
| `tntgames.arena.radius`, `arena.layer-gap`, `arena.height`, `arena.blocks-per-tick` | 16 blocks each side of centre, 7 blocks between layers, top floor at Y 112, up to 512 initial placements or repair writes per tick |
| `tntgames.arena.theme`, `tntgames.seed` | Choose `copper`, `sandstone`, `trial` or `auto`. Automatic selection and powder snow positions derive from the seed, which is random by default. Define additional themes in YAML under `tntgames.themes`. |
| `tntgames.modes.<mode>.layers` | Three for TNT Run and PvP Run, one for TNT Tag, two for each Spleef mode |
| `tntgames.run.vanish-ticks`, `tntgames.anti-camp-ticks`, `tntgames.match-ticks` | 8, 220 and 12000 ticks respectively. TNT Tag uses its own round timer. |
| `tntgames.tag.*` | Fuse length, reset time, pass lock, players per bomb and carrier/runner movement speeds |
| `tntgames.spleef.*`, `tntgames.splegg.*`, `tntgames.pvprun.*` | Powder snow percentage, snowball supply and knockback, egg cooldown, and PvP Run lives and knockback. Set Spleef knockback to 0 to disable snowball pushes. |
| `tntgames.breeze.*` | Spawn delay, gust interval, radius, knockback and orbit speed. Set `start-ticks` to 0 to disable the Breeze. |
| `tntgames.powers.<ability>.*` | Cooldown, uses, boost strength, lift and radius as applicable. Use `uses: -1` for unlimited uses or `uses: 0` to disable an ability. |

## Match results

The framework reports `MatchResult.game_type = tntgames` and `MatchResult.mode` equal to the configured ID. Since stored stats aggregate by game type, every mode-specific key starts with that ID and an underscore. For example, the sum of TNT Tag wins is `tnttag_wins`. Pure spectators are excluded.

| Key | Delta |
| --- | --- |
| `games_played`, `<mode>_games_played` | 1 for each entrant when the match begins |
| `wins`, `<mode>_wins` | 1 for the winner |
| `deaths`, `<mode>_deaths` | 1 per elimination or each PvP Run life lost |
| `kills`, `assists`, `<mode>_kills`, `<mode>_assists` | Credit for recent opposing knockback before a life is lost in PvP Run or an elimination in Spleef or Bow Spleef |
| `<mode>_blocks_broken` | Actual floor tiles removed. Run modes credit the first contact. Other breaks are credited to the tool or projectile user, or the player whose idle timer expired. |
| `<mode>_survived_seconds` | Whole seconds of play from match start to elimination or result, measured by the game clock |
| `<mode>_powerups_used` | Successful double jumps, wind boosts, triple shots or repulsors |
| `tnttag_tags` | Successful bomb transfers initiated by the player |
| `<mode>_placement` | One-based finishing position. Read the individual match result for that match’s place. The stats store sums deltas across matches. |

The shared cosmetic hooks receive projectile launches for bows, eggs and snowballs, deaths including intermediate PvP Run lives, credited kills and online winners. Wind boosts and bomb explosions use local audiovisual effects.

## Verification

```sh
./gradlew :games:tntgames:build --console=plain
python3 tools/bots/local.py tntrun
python3 tools/bots/local.py tnttag
```

The TNT Run scenario uses three protocol clients. Two drop through both floor layers and the third wins. In TNT Tag, the fixture places two clients within melee range. One transfers the bomb with a hit, and the recipient explodes. Both scenarios require a standalone result and a clean Paper exit. [Headless fixture setup](../testing-e2e.md)
