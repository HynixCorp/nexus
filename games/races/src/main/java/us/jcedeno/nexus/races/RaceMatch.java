package us.jcedeno.nexus.races;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.util.Vector;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameMessages;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.participant.Participant.State;
import us.jcedeno.nexus.game.phase.CountdownPhase;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.phase.WaitingPhase;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;

final class RaceMatch {
    private record Party(List<UUID> members, long deadline) {}

    private final GameSession session;
    private final NexusApi api;
    private final RaceSettings settings;
    private final RaceCourse course;
    private final RaceArena arena;
    private final RaceRecords records;
    private final World world;
    private final Location lobby;
    private final RaceTraps traps;
    private final RaceBoats boats;
    private final GameMessages messages;
    private final boolean custom;
    private final Map<String, Party> parties = new HashMap<>();
    private final Map<UUID, Integer> seats = new HashMap<>();
    private final Map<UUID, Integer> roundWins = new HashMap<>();
    private final Map<UUID, Long> bestTimes = new HashMap<>();
    private final Map<UUID, Long> windCooldowns = new HashMap<>();
    private final Map<UUID, Long> resetCooldowns = new HashMap<>();
    private List<UUID> roster = List.of();
    private RaceRound round;
    private long startedNanos;
    private long matchNanos;
    private List<Participant> pendingResult;
    private long clock;
    private long nextRound;
    private int roundNumber;
    private int trapperCursor;
    private boolean ready;
    private boolean hostRequested;
    private boolean playing;

    RaceMatch(GameSession session, NexusApi api, RaceSettings settings, RaceCourse course, RaceArena arena,
              RaceRecords records, World world, Location lobby) {
        this.session = session;
        this.api = api;
        this.settings = settings;
        this.course = course;
        this.arena = arena;
        this.records = records;
        this.world = world;
        this.lobby = lobby;
        custom = api.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
        traps = new RaceTraps(world, course.traps, settings.deathrun());
        boats = new RaceBoats(world, settings.boat(), course);
        messages = new GameMessages(session.plugin());
    }

    Phase waiting() {
        return new WaitingPhase(session, this::play) {
            @Override public void onTick(long ticks) {
                clock++;
                if (!ready) {
                    try {
                        ready = arena.prepare();
                    } catch (RuntimeException failure) {
                        session.plugin().getLogger().log(Level.SEVERE, "Could not prepare Races arena", failure);
                        session.end(List.of());
                        return;
                    }
                }
                if (!canStart() || custom && !hostRequested) return;
                session.transition(new CountdownPhase(session, RaceMatch.this::waiting, RaceMatch.this::play) {
                    @Override public void onTick(long elapsed) {
                        clock++;
                        if (canStart()) super.onTick(elapsed);
                        else {
                            hostRequested = false;
                            session.transition(RaceMatch.this.waiting());
                        }
                    }
                });
            }
        };
    }

    private boolean canStart() {
        var entrants = session.alive();
        if (!ready || entrants.size() < settings.minimum() || !session.tournamentReady()
            || api.status().drainRequested() || entrants.stream().anyMatch(p -> p.state() != State.ALIVE)) return false;
        Set<UUID> online = new java.util.HashSet<>(entrants.stream().map(Participant::uuid).toList());
        parties.values().removeIf(party -> party.deadline() <= clock || online.containsAll(party.members()));
        return parties.isEmpty();
    }

    void assignment(MatchAssignments.Arrival arrival) {
        if (session.state() == GameState.GAME_STATE_WAITING || session.state() == GameState.GAME_STATE_STARTING) {
            // The queue reservation expires after 15 seconds. Give the rest of the party time to transfer.
            parties.putIfAbsent(arrival.ticketId(), new Party(arrival.party(), clock + 300));
        }
    }

    private Phase play() {
        return new Phase() {
            @Override public String id() { return "race"; }
            @Override public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }
            @Override public void onEnter() { startMatch(); }
            @Override public void onTick(long ticks) { tick(ticks); }
            @Override public void onExit() {
                playing = false;
                traps.reset();
                boats.reset();
            }
        };
    }

    private void startMatch() {
        roster = session.alive().stream().map(Participant::uuid).toList();
        for (int seat = 0; seat < roster.size(); seat++) {
            UUID player = roster.get(seat);
            seats.put(player, seat);
            session.stat(player, "games_played", 1);
        }
        playing = true;
        matchNanos = System.nanoTime();
        startRound();
    }

    private void startRound() {
        var entrants = roster.stream().filter(id -> session.participant(id)
            .map(p -> p.state() == State.ALIVE).orElse(false)).toList();
        if (entrants.size() < (deathrun() ? 2 : 1)) {
            finishMatch();
            return;
        }
        Set<UUID> trappers = new LinkedHashSet<>();
        if (deathrun()) {
            // At least one runner remains. Advance through the original seats across rounds.
            int count = Math.min(settings.deathrun().trappers(), Math.min(entrants.size() - 1, entrants.size() / 2));
            while (trappers.size() < count) {
                UUID next = roster.get(trapperCursor);
                trapperCursor = (trapperCursor + 1) % roster.size();
                if (entrants.contains(next)) trappers.add(next);
            }
        }
        int laps = boatMode() ? settings.boat().laps() : 1;
        round = new RaceRound(entrants, trappers, course.gates.size(), laps, clock, settings.limit());
        roundNumber++;
        windCooldowns.clear();
        resetCooldowns.clear();
        startedNanos = System.nanoTime();
        for (Player player : session.plugin().getServer().getOnlinePlayers()) {
            if (entrant(player)) spawn(player, false);
            else spectate(player);
        }
        messages.broadcast("races.go", number("round", roundNumber));
    }

    private void tick(long ticks) {
        clock++;
        if (pendingResult != null) {
            if (System.nanoTime() - matchNanos >= Duration.ofSeconds(15).toNanos()) session.end(pendingResult);
            return;
        }
        if (round == null) {
            if (clock >= nextRound) startRound();
            return;
        }
        traps.tick(clock);
        if (boatMode()) {
            boats.tick(clock);
            if (clock % 5 == 0) {
                for (var box : course.itemBoxes) {
                    world.spawnParticle(Particle.END_ROD, box.middle().above(world).add(0, .2, 0), 3, 0.75, .15, .75, 0);
                }
            }
        }
        for (var p : session.participants()) {
            var entry = round.entry(p.uuid());
            if (entry == null || !entry.active()) continue;
            if (p.state() == State.ELIMINATED) {
                entry.lost = true;
                boats.remove(p.uuid());
            } else if (p.state() == State.ALIVE) {
                p.player().ifPresent(player -> checkPlayer(player, entry, ticks));
            }
        }
        if (round.remaining(clock) == 0 || !round.hasRunners()) finishRound();
    }

    private void checkPlayer(Player player, RaceRound.Entry entry, long ticks) {
        if (ticks % 20 == 0) {
            long idle = clock - entry.lastInput;
            if (idle >= settings.afk()) {
                entry.lost = true;
                boats.remove(player.getUniqueId());
                tell(player, "races.afk");
                session.participant(player.getUniqueId()).ifPresent(p -> session.eliminate(p, GameSession.EliminationCause.DISQUALIFIED));
                spectate(player);
                return;
            }
            if (!entry.warned && settings.afkWarning() > 0 && idle >= settings.afk() - settings.afkWarning()) {
                entry.warned = true;
                tell(player, "races.afk-warning", number("seconds", Math.ceilDiv(settings.afk() - idle, 20)));
            }
        }
        if (!world.equals(player.getWorld())) return;
        if (boatMode()) {
            var boat = boats.boat(player.getUniqueId());
            if (boat == null || !boat.isValid() || !boat.equals(player.getVehicle())) {
                if (clock > resetCooldowns.getOrDefault(player.getUniqueId(), 0L)) reset(player, false);
            } else {
                var current = player.getCurrentInput();
                if (current.isForward() || current.isBackward() || current.isLeft() || current.isRight()) input(player);
                boatMoved(boat, boat.getLocation());
            }
        } else {
            footPosition(player, player.getLocation());
        }
    }

    private boolean deathrun() { return settings.mode() == RaceSettings.Mode.DEATHRUN; }
    private boolean boatMode() { return settings.mode() == RaceSettings.Mode.BOAT; }

    boolean owns(World candidate) { return world.equals(candidate); }

    private boolean entrant(Player player) {
        var entry = round == null ? null : round.entry(player.getUniqueId());
        return entry != null && entry.active();
    }

    void join(Player player) {
        api.sidebars().show(player, viewer -> text(viewer, "races.title"), this::sidebar, 10);
        if (session.state() == GameState.GAME_STATE_IN_GAME || session.state() == GameState.GAME_STATE_ENDING) {
            if (playing && entrant(player) && session.participant(player.getUniqueId()).map(p -> p.state() == State.ALIVE).orElse(false)) {
                round.input(player.getUniqueId(), clock);
                spawn(player, false);
            } else spectate(player);
        } else if (!session.spectators().isSpectator(player)) {
            player.setGameMode(GameMode.ADVENTURE);
            player.getInventory().clear();
            player.teleport(lobby);
        }
    }

    void quit(Player player) {
        boats.remove(player.getUniqueId());
        api.sidebars().hide(player);
    }

    private void spawn(Player player, boolean preserveItems) {
        var id = player.getUniqueId();
        var entry = round.entry(id);
        session.spectators().remove(player);
        player.setGameMode(GameMode.ADVENTURE);
        player.setCollidable(false);
        player.setFireTicks(0);
        player.setFallDistance(0);
        player.setFoodLevel(20);
        player.setSaturation(20);
        if (!preserveItems) player.getInventory().clear();
        var spawn = entry.trapper ? course.trapperStart(world) : course.start(world, seats.get(id), entry.checkpoint, settings.mode());
        if (boatMode() && !preserveItems) boats.remove(id);
        if (boatMode()) resetCooldowns.put(id, clock + 4);
        player.leaveVehicle();
        player.teleport(spawn, TeleportCause.PLUGIN);
        player.setVelocity(new Vector());
        if (boatMode()) boats.mount(player, spawn);
        if (!preserveItems) tell(player, entry.trapper ? "races.trapper" : "races.mode." + settings.mode().id());
    }

    private void spectate(Player player) {
        player.getInventory().clear();
        boats.remove(player.getUniqueId());
        session.spectators().makeSpectator(player);
        player.teleport(course.gallery(world), TeleportCause.PLUGIN);
    }

    void input(Player player) {
        if (playing && round != null) round.input(player.getUniqueId(), clock);
    }

    private boolean active(Player player) {
        return playing && round != null && owns(player.getWorld()) && entrant(player) && player.getGameMode() == GameMode.ADVENTURE;
    }

    void moved(Player player, Location destination) {
        if (!active(player) || boatMode()) return;
        input(player);
        footPosition(player, destination);
    }

    private void footPosition(Player player, Location at) {
        if (!active(player) || !owns(at.getWorld())) return;
        var entry = round.entry(player.getUniqueId());
        if (entry.trapper) {
            if (course.offFootCourse(at) || at.getX() < 4.5) spawn(player, true);
            return;
        }
        int next = entry.checkpoint;
        if (settings.mode() == RaceSettings.Mode.DROPPER) {
            if (course.dropLanded(at, next)) pass(player, next);
            else if (course.dropMiss(at, next)) reset(player, true);
            return;
        }
        if (deathrun()) {
            UUID owner = traps.lavaOwner(at, clock);
            if (owner != null || course.offFootCourse(at) || at.getX() > 3.5) {
                lose(player, at, owner == null ? traps.fallOwner(at, clock) : owner);
                return;
            }
        } else if (course.offFootCourse(at)) {
            reset(player, true);
        } else {
            wind(player, at);
        }
        if (course.gates.get(next).crosses(at)) pass(player, next);
    }

    private void wind(Player player, Location at) {
        var id = player.getUniqueId();
        if (windCooldowns.getOrDefault(id, 0L) > clock) return;
        for (var pad : course.windPads) {
            if (at.getBlockX() != pad.tile().x() || at.getBlockZ() != pad.tile().z()
                || at.getY() < pad.tile().y() + 0.9 || at.getY() >= pad.tile().y() + 1.3) continue;
            Vector flight = pad.target().center(world).toVector().subtract(at.toVector()).setY(0).normalize()
                .multiply(settings.parkour().horizontal()).setY(settings.parkour().vertical());
            windCooldowns.put(id, clock + 30);
            player.setVelocity(flight);
            player.sendActionBar(text(player, "races.wind-boost"));
            world.spawnParticle(Particle.GUST_EMITTER_SMALL, at, 1);
            player.playSound(at, Sound.ENTITY_BREEZE_WIND_BURST, 0.7f, 1.3f);
            break;
        }
    }

    boolean controls(Boat boat) { return boats.driver(boat) != null; }

    void boatMoved(Boat boat, Location at) {
        UUID driver = boats.driver(boat);
        if (driver == null || clock <= resetCooldowns.getOrDefault(driver, 0L)) return;
        var player = session.plugin().getServer().getPlayer(driver);
        if (player == null || !active(player) || !boat.equals(player.getVehicle())) return;
        if (course.offBoatTrack(at)) {
            reset(player, true);
            return;
        }
        var item = boats.pickup(driver, at, clock);
        if (item != null) {
            Component label = text(player, "races.item." + item.key());
            boats.give(player, item, label);
            tell(player, "races.pickup", Placeholder.component("item", label));
        }
        var entry = round.entry(driver);
        if (course.gates.get(entry.checkpoint).crosses(at)) pass(player, entry.checkpoint);
    }

    void useItem(Player player) {
        if (!boatMode() || !active(player)) return;
        input(player);
        var item = boats.use(player, clock);
        if (item != null) tell(player, "races.used", Placeholder.component("item", text(player, "races.item." + item.key())));
    }

    boolean trap(Player player, RaceCourse.Tile control) {
        if (!deathrun() || !active(player) || !round.entry(player.getUniqueId()).trapper) return false;
        input(player);
        var runners = world.getPlayers().stream().filter(this::active)
            .filter(runner -> !round.entry(runner.getUniqueId()).trapper).toList();
        boolean activated = traps.activate(control, player.getUniqueId(), clock, round, runners);
        tell(player, activated ? "races.trap-activated" : "races.trap-unavailable");
        return activated;
    }

    void arrowHit(Arrow arrow, Player player) {
        UUID owner = traps.arrowHit(arrow);
        if (owner != null && player != null && active(player) && !round.entry(player.getUniqueId()).trapper) {
            lose(player, player.getLocation(), owner);
        }
    }

    private void lose(Player player, Location at, UUID trapper) {
        if (!active(player)) return;
        UUID id = player.getUniqueId();
        round.entry(id).lost = true;
        session.stat(id, "deaths", 1);
        api.cosmetics().death(player, at);
        if (trapper != null) {
            session.stat(trapper, "kills", 1);
            session.participant(trapper).flatMap(Participant::player)
                .ifPresent(killer -> api.cosmetics().kill(killer, player, at, true));
        }
        tell(player, "races.out");
        spectate(player);
    }

    private void reset(Player player, boolean automatic) {
        if (!active(player) || deathrun()) return;
        UUID id = player.getUniqueId();
        session.stat(id, "resets", 1);
        if (automatic) {
            session.stat(id, "deaths", 1);
            api.cosmetics().death(player, player.getLocation());
        }
        tell(player, "races.reset");
        spawn(player, true);
    }

    void reset(Player player) {
        input(player);
        reset(player, false);
    }

    private void pass(Player player, int gate) {
        UUID id = player.getUniqueId();
        long elapsed = (System.nanoTime() - startedNanos) / 1_000_000L;
        switch (round.pass(id, gate, clock, elapsed, settings.finishWindow())) {
            case IGNORED -> { }
            case CHECKPOINT -> {
                tell(player, "races.checkpoint", number("checkpoint", gate + 1), number("total", course.gates.size()));
                if (settings.mode() == RaceSettings.Mode.DROPPER) spawn(player, true);
            }
            case LAP -> messages.broadcast("races.lap", Placeholder.unparsed("player", player.getName()),
                number("lap", round.entry(id).laps), number("laps", settings.boat().laps()));
            case FINISH -> {
                var finish = round.order().getLast();
                session.stat(id, "finishes", 1);
                if (deathrun()) roundWins.merge(id, 1, Integer::sum);
                var objective = player.getLocation();
                api.cosmetics().objective(player, objective, "finish");
                messages.broadcast("races.finish", number("place", finish.place()), Placeholder.unparsed("player", player.getName()),
                    time(finish.elapsedMs()));
                if (records.plausible(finish.elapsedMs())) bestTimes.merge(id, finish.elapsedMs(), Math::min);
                watch(player, records.record(id, finish.elapsedMs()), improved -> {
                    if (improved) tell(player, "races.personal-best", time(finish.elapsedMs()));
                });
                spectate(player);
            }
        }
    }

    private void finishRound() {
        var order = round.order();
        if (!deathrun()) {
            end(order.isEmpty() ? List.of() : List.of(order.getFirst().player()));
            return;
        }
        if (!round.hasRunners() && order.isEmpty() && round.hasTrappers()) {
            for (UUID id : roster) {
                var entry = round.entry(id);
                if (entry != null && entry.trapper && entry.active()) roundWins.merge(id, 1, Integer::sum);
            }
            messages.broadcast("races.trappers-win", number("round", roundNumber));
        } else {
            messages.broadcast(order.isEmpty() ? "races.round-draw" : "races.runners-win", number("round", roundNumber));
        }
        if (roundNumber >= settings.deathrun().rounds()) {
            finishMatch();
            return;
        }
        round = null;
        traps.reset();
        world.getPlayers().forEach(this::spectate);
        nextRound = clock + settings.deathrun().intermission();
        messages.broadcast("races.intermission", number("seconds", settings.deathrun().intermission() / 20));
    }

    private void finishMatch() {
        int best = roundWins.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        end(best == 0 ? List.of() : roster.stream().filter(id -> roundWins.getOrDefault(id, 0) == best).toList());
    }

    private void end(List<UUID> winnerIds) {
        playing = false;
        world.getPlayers().stream().filter(player -> !session.spectators().isSpectator(player)).toList().forEach(this::spectate);
        bestTimes.forEach((player, millis) -> session.stat(player, "best_time_ms", millis));
        var winners = winnerIds.stream().flatMap(id -> session.participant(id).stream()).toList();
        if (winners.isEmpty()) messages.broadcast("races.no-winner");
        else {
            int delay = GameSettings.of(session).integer("game.recycle-seconds", 12, 0, 3600);
            api.cosmetics().victory(winners.stream().flatMap(winner -> winner.player().stream()).toList(), Duration.ofSeconds(delay));
        }
        // Match intake requires a 15-second duration. Keep a very fast managed result eligible.
        if (!api.standalone() && System.nanoTime() - matchNanos < Duration.ofSeconds(15).toNanos()) {
            pendingResult = winners;
        } else {
            session.end(winners);
        }
    }

    boolean host(Player player) {
        return custom && (player.hasPermission("nexus.races.host")
            || api.context().ownerUuid().filter(player.getUniqueId().toString()::equals).isPresent());
    }

    int hostRequest(Player player, boolean start) {
        var state = session.state();
        if (!host(player) || state != GameState.GAME_STATE_WAITING && state != GameState.GAME_STATE_STARTING) return 0;
        if (start && !canStart()) {
            tell(player, "races.host-unavailable", number("minimum", settings.minimum()));
            return 0;
        }
        hostRequested = start;
        if (!start && state == GameState.GAME_STATE_STARTING) session.transition(waiting());
        tell(player, start ? "races.host-start" : "races.host-cancel");
        return 1;
    }

    void personalBest(Player player) {
        watch(player, records.best(player.getUniqueId()), time -> {
            if (time > 0) tell(player, "races.show-best", time(time));
            else tell(player, "races.no-best");
        });
    }

    private <T> void watch(Player player, java.util.concurrent.CompletableFuture<T> future, Consumer<T> reply) {
        var plugin = session.plugin();
        future.whenComplete((value, failure) -> {
            if (failure != null) plugin.getLogger().log(Level.WARNING, "Could not access Races personal best for " + player.getUniqueId(), failure);
            if (plugin.isEnabled()) plugin.getServer().getScheduler().runTask(plugin, () -> {
                if (plugin.getServer().getPlayer(player.getUniqueId()) != player) return;
                if (failure != null) tell(player, "races.best-unavailable");
                else reply.accept(value);
            });
        });
    }

    private List<Component> sidebar(Player viewer) {
        var lines = new ArrayList<Component>();
        lines.add(text(viewer, "races.name." + settings.mode().id()));
        if (session.state() == GameState.GAME_STATE_ENDING || pendingResult != null) lines.add(text(viewer, "races.ending"));
        else if (!playing) lines.add(text(viewer, ready ? "races.waiting" : "races.building",
            number("players", session.alive().size()), number("minimum", settings.minimum())));
        else if (round == null) lines.add(text(viewer, "races.intermission", number("seconds", Math.ceilDiv(Math.max(0, nextRound - clock), 20))));
        else {
            lines.add(text(viewer, "races.time-left", number("seconds", Math.ceilDiv(round.remaining(clock), 20))));
            var entry = round.entry(viewer.getUniqueId());
            if (entry != null && entry.active()) {
                if (entry.trapper) lines.add(text(viewer, "races.role-trapper"));
                else if (boatMode()) lines.add(text(viewer, "races.current-lap", number("lap", entry.laps + 1), number("laps", settings.boat().laps())));
                if (!entry.trapper) lines.add(text(viewer, "races.next-checkpoint", number("checkpoint", entry.checkpoint + 1),
                    number("total", course.gates.size())));
            }
            for (var finish : round.order().stream().limit(3).toList()) {
                session.participant(finish.player()).ifPresent(p -> lines.add(text(viewer, "races.place", number("place", finish.place()),
                    Placeholder.unparsed("player", p.name()), time(finish.elapsedMs()))));
            }
        }
        return lines;
    }

    private Component text(Player player, String key, TagResolver... tags) { return messages.text(player, key, tags); }
    private void tell(Player player, String key, TagResolver... tags) { player.sendMessage(text(player, key, tags)); }

    private static TagResolver number(String key, long value) { return Placeholder.unparsed(key, Long.toString(value)); }
    private static TagResolver time(long millis) {
        return Placeholder.unparsed("time", String.format(java.util.Locale.ROOT, "%d.%03d", millis / 1000, millis % 1000));
    }

    void close() {
        boats.reset();
        traps.reset();
        for (Player player : world.getPlayers()) {
            player.setCollidable(true);
            player.teleport(lobby);
        }
        session.plugin().getServer().getOnlinePlayers().forEach(api.sidebars()::hide);
    }
}
