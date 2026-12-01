# Build a minigame in 50 lines

Shade `:platform:game-api` into the game plugin and declare NexusCore as a required Paper server dependency with `load: BEFORE` and `join-classpath: true`. The example gives each entrant a kit and a loot roll, waits for two players, and awards the last survivor a win.

```java
import java.util.List;
import java.util.random.RandomGenerator;
import org.bukkit.event.*;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.game.*;
import us.jcedeno.nexus.game.kit.KitRegistry;
import us.jcedeno.nexus.game.loot.LootTable;
import us.jcedeno.nexus.game.phase.*;
import us.jcedeno.nexus.proto.v1.GameState;

public final class Duel extends JavaPlugin {
    @Override public void onEnable() {
        saveDefaultConfig();
        var kits = new KitRegistry(getConfig().getConfigurationSection("kits"));
        var loot = new LootTable(getConfig().getConfigurationSection("tiers"));
        var definition = new GameDefinition("duel", "Duel", 2, 2, List.of("solo"));
        GameBootstrap.start(this, definition, game -> new WaitingPhase(game, () -> {
            class Battle implements Phase, Listener {
                public String id() { return "battle"; }
                public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }
                public List<Listener> listeners() { return List.of(this); }
                public void onEnter() {
                    var rng = RandomGenerator.getDefault();
                    game.alive().forEach(p -> p.player().ifPresent(player -> {
                        kits.random(rng).apply(player, rng);
                        loot.roll(rng).forEach(item -> player.getInventory().addItem(item));
                    }));
                }
                @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
                public void death(PlayerDeathEvent event) {
                    game.participant(event.getPlayer().getUniqueId())
                        .ifPresent(p -> game.eliminate(p, GameSession.EliminationCause.KILLED));
                }
                public void onTick(long ticks) {
                    if (game.alive().size() <= 1) game.end(game.alive());
                }
            }
            return new Battle();
        }));
    }
}
```

Ship the following `config.yml` with the plugin. Item slots use indices 0–35. Armor uses Bukkit equipment slot names. A scalar amount, enchantment level or roll count gives a fixed value. A min/max mapping samples both endpoints inclusively.

```yaml
game:
  countdown-seconds: 8
  disconnect-grace-seconds: 30
kits:
  scout:
    weight: 1
    items:
      '0': {material: stone_sword}
    armor:
      feet: {material: leather_boots}
    effects:
      speed: {level: 1, ticks: 200}
tiers:
  common:
    weight: 4
    rolls: {min: 1, max: 2}
    items:
      food: {material: bread, amount: {min: 1, max: 3}, weight: 5}
      weapon:
        material: iron_sword
        weight: 1
        enchants:
          sharpness: {min: 1, max: 2}
```

Call `KitMenu.open(game, player, kits, selection)` to let an entrant choose a kit before play. The callback receives the selected loadout.

## Session behavior

Call session methods on the Paper main thread. The framework registers each phase's listeners before its enter callback, runs a tick every server tick, then calls its exit callback and unregisters its listeners. Enter/exit callbacks may request another transition. The driver processes ordinary nested requests in order. Calling `end` supersedes queued transitions and any pending gameplay enter. A phase receives an exit callback only if its enter callback began. Use a fresh listener instance per phase so unregistering it cannot remove another registration.

On the first in-game transition the session assigns teams and starts the clock, then dispatches `PhaseChangeEvent`, dispatches `GameStartEvent`, and calls the phase's `onEnter`, in that order. Calling `end` during the phase-change event skips both start and enter. Calling it during the start event skips enter. Ending during the previous phase's exit skips the superseded destination entirely.

Events use synchronous Bukkit dispatch. The first `end` freezes stats and winners before firing `GameEndEvent` once. A listener can therefore receive a nested end event while the original Bukkit dispatch is still on the stack. The framework dispatches the ending phase change after end listeners return and the current transition callback unwinds. Repeated end or elimination calls cannot award more stats after the result is frozen.

`alive()` includes players in disconnect grace so a brief disconnect cannot prematurely award victory. Use `p.state() == Participant.State.ALIVE` to select online entrants. Pregame expiry releases a reserved slot. In-game expiry calls `eliminate`. A reconnect before expiry restores the same participant and team.

Games decide which deaths end a life. `eliminate` is idempotent and publishes `ParticipantEliminatedEvent` after updating kills, assists and deaths. The last eligible attacker gets kill credit for environmental deaths in the configured time window. Earlier distinct attackers in that window earn assists. Damage accumulates as whole health points with fractional carry. Read a delta with `p.stat("deaths")` and record custom deltas with `game.stat(p.uuid(), "objectives", 1)`.

`end(winners)` awards wins, snapshots the participant roster and deltas, dispatches a match result, and enters the celebration phase. Pure spectators are excluded from the report. The session creates and logs a result UUID at match start (on end for a pregame abort). The in-memory outbox retries the same result and ID after 1, 2, 4, 8, then 10 seconds between failed attempts. Recycle waits asynchronously for acknowledgment before requesting shutdown. A recycle requested before end checks for a pending result on the next server tick, so other listeners in the same dispatch can still end the match. The first recycle delay wins.

Set `game.result-flush-seconds` to bound the wait (default 30 seconds, measured in server ticks, 0 for immediate release). If the deadline expires, the plugin logs the full result as protobuf JSON at SEVERE, requests shutdown, and continues delivery attempts while enabled. The outbox lives in the server process and cannot survive an abrupt process loss. Standalone play schedules a Bukkit shutdown. The platform owns transfer and pod recycling.

## Game settings and player controls

Server context settings override game YAML, which overrides the packaged framework defaults. The first declared mode and the definition's player bounds supply the game-specific defaults. Set `game.mode`, `game.min-players`, `game.max-players`, `game.disconnect-grace-seconds`, `game.countdown-seconds`, `game.kill-credit-seconds`, `game.recycle-seconds`, `game.friendly-fire` `game.shutdown-retry-seconds` and `game.invite-seconds` as needed.

Players form groups during waiting and countdown with `/team create`, `/team invite <player>`, `/team accept`, `/team leave` and `/team list`. Solo, duos, trios, squads and teams-N determine team size. Assignment preserves friends, merges small groups when several groups can fit, and fills free places in shuffled player order. `@message` and `/tc message` reach playing teammates. Spectators can use `/spec` to select a living player and chat with other spectators.

Framework message overrides belong in `lang/en_US.yml` and optional locale bundles. Keys and default MiniMessage templates are in `src/main/resources/nexus-game/lang/en_US.yml`.

## Arenas, chests and UI

```java
var worlds = new WorldReset(plugin);
var world = worlds.create("duel", new VoidChunkGenerator());
var floor = new Location(world, 0, 96, 0);
var ready = new ArenaBuilder(plugin, 512).enclosed(floor, 12, 6, 2);
ready.thenAccept(arena -> player.teleportAsync(arena.spawns().getFirst()));
```

Wait for the arena future before opening the match. Builders take a floor location in empty space, request missing chunks asynchronously, and apply at most the requested block writes per tick. The same builder exposes `islands`, `pedestalRing` and `circularPlatform`. Results include a center, separate player spawns, and chest positions. `WorldReset.delete` unloads an empty owned world and removes its files off-thread. `SafeLocations.find` searches loaded columns, and `BorderSchedule.tick` advances a data-defined shrink schedule.

Create a `ChestFiller` with the plugin, arena cuboid, loot table and RNG. Call `register()` once or include the filler in a phase's listener list. `refill(null, false, 2)` stocks all chests, sampling a tier per chest and visiting two chunks per batch. `refill("common", true, 2)` restocks only opened chests in the named tier. Wait for the future or handle `ChestRefillEvent`. Close the filler when retiring the region.

Use `ScoreboardTemplate.show` with the core sidebar service, translated line keys and a per-player tag resolver. A phase can own a `Countdown` boss bar, call its `tick` method with current viewers and close it on exit. `GameMessages.broadcast` adds the localized game prefix and resolves tags per viewer.

## Verification

Run `./gradlew :platform:game-api:build --console=plain` from the repository root. The suite uses deterministic Java tests and mocked Paper interfaces, including match reporting and graceful reconnection.

## Shared match components

- Draw repeatedly from `WeightedPool.draw` for independent loot rolls. Use `drawWithoutReplacement` when each pool entry can appear once per chest. `ItemRoll` rolls inclusive stack sizes and enchantment levels. Use `rollOrdered` to sample multiple enchantments in registry-key order across server starts.
- Keep one `RefillOnOpen<K>` per match for lazy chest stocking. Validate the chest and player, then call `fill` with the chest key, current generation and stocking callback. Increment the generation when announcing a refill. A special chest can keep a separate generation.
- `KitRoller<T>` rolls one weighted choice per equipment group and spends the exact point budget. `Ballot<T>` samples options, accepts one replaceable vote per UUID and breaks ties using the supplied random generator.
- `BorderSchedule.Shrink` describes a hold followed by a linear shrink. Bind it to a world border and advance the returned schedule with elapsed fight ticks. Use `radiusAt` for displays.
- `ScatterLayout` groups nearby spawns around separated grid anchors and delegates terrain checks to the game. `IslandLayout` places seeded island footprints and exposes a palette index and shape seed for each island. `DuelRings` builds multiple pits and spectator galleries with a per-tick block budget. Call `tick` until it is ready and `close` when retiring it.
- `ChunkLoadQueue<T>` takes ordered build jobs and keeps at most a configured number of Paper chunk requests outstanding. Call `request` and `pollReady` on the server thread. Completed jobs can be applied over several ticks.
- Call `session.recordKnockback(attacker, victim)` after applying a validated zero-damage projectile hit. It uses the same history and `game.kill-credit-seconds` window as damaging hits. The elimination event, kill feed and match stats receive the same credited attacker.
- `KnockoutTournament` assigns concurrent bouts to ring indexes, rotates byes across contenders and advances winners. The game controls timing, decides which eliminations resolve each bout and awards gear. The tournament can resolve a timed-out bout by remaining health and recorded damage.

`GameBootstrap.start` also accepts queue aliases for team sizing. The session still reports the configured mode. Meetup passes `Map.of("teams", "teams-4")` to share team assignment, invitations and chat across both settings.

JUnit tests can add `testImplementation(project(":platform:testing"))` and register `PaperExtension`. Call `paper.enable` to mount a session during plugin enable, and install `FakeNexusApi` to capture status snapshots, reports and shutdown requests. `MatchDriver` adds players, fires death events and advances scheduled phase ticks.
