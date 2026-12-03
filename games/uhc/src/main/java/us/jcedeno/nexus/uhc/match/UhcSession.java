package us.jcedeno.nexus.uhc.match;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.MatchResultOutbox;
import us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival;
import us.jcedeno.nexus.game.assignment.TournamentRoster;
import us.jcedeno.nexus.game.event.GameEndEvent;
import us.jcedeno.nexus.game.event.GameStartEvent;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import us.jcedeno.nexus.game.event.ParticipantJoinEvent;
import us.jcedeno.nexus.game.event.PhaseChangeEvent;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.spectator.DefaultSpectatorService;
import us.jcedeno.nexus.game.spectator.SpectatorService;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.MatchResult;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.StatDeltas;
import us.jcedeno.nexus.uhc.config.Rule;
import us.jcedeno.nexus.uhc.config.UhcSettings;
import us.jcedeno.nexus.uhc.team.UhcTeams;
import static us.jcedeno.nexus.game.participant.Participant.State.*;
import static us.jcedeno.nexus.proto.v1.GameState.*;

/** GameSession with UHC admissions, offline bodies and restoration of eliminated players. */
public final class UhcSession implements GameSession {
    private static final long KILL_CREDIT_TICKS = 200;
    private final Plugin plugin;
    private final NexusApi api;
    private final GameDefinition definition;
    private final Map<UUID, Entrant> roster = new LinkedHashMap<>();
    private final DisconnectTimers deadlines = new DisconnectTimers();
    private final DefaultSpectatorService spectators;
    private final UhcTeams teams;
    private final TournamentRoster tournament;
    private final Consumer<Collection<Participant>> onEnding;
    private UhcSettings rules;
    private Phase phase;
    private final ArrayDeque<Phase> pendingPhases = new ArrayDeque<>();
    private long phaseTicks;
    private long ticks;
    private long startedAt;
    private UUID resultId;
    private boolean advertised = true;
    private boolean started;
    private boolean ended;
    private boolean switchingPhase;
    private boolean dispatchingEnd;
    private boolean recycleRequested;
    private final MatchResultOutbox outbox;
    private int publishedSlots = -1;

    /** Creates a session with no admitted players or active phase. */
    public UhcSession(Plugin plugin, NexusApi api, UhcSettings rules, GameDefinition definition,
                      Consumer<Collection<Participant>> onEnding) {
        this.plugin = plugin;
        this.api = api;
        this.rules = rules;
        this.definition = definition;
        this.onEnding = onEnding;
        int flushSeconds = api.context().intSetting("game.result-flush-seconds", 30);
        outbox = new MatchResultOutbox(plugin, api.status(), flushSeconds < 0 ? 30 : flushSeconds);
        spectators = new DefaultSpectatorService(plugin);
        tournament = new TournamentRoster(api.context());
        teams = new UhcTeams(rules, () -> alive().stream().map(Participant::uuid).toList(), this::inContention);
    }

    /** Applies validated lobby edits and publishes available capacity. */
    public void configure(UhcSettings updated) {
        rules = updated;
        teams.configure(updated);
        api.status().metadata("mode", mode());
        publishSlots();
    }

    /** Updates public matchmaking visibility while preserving direct whitelist admission. */
    public void advertise(boolean visible) {
        advertised = visible;
        publishSlots();
    }

    Saved snapshot() {
        long now = System.nanoTime();
        var entrants = roster.values().stream().filter(entrant -> entrant.state != SPECTATING).map(entrant -> {
            var hits = new LinkedHashMap<UUID, Long>();
            entrant.hits.forEach((id, at) -> {
                if (ticks - at <= KILL_CREDIT_TICKS) hits.put(id, at - startedAt);
            });
            return new SavedEntrant(entrant.uuid, entrant.name, entrant.state, Map.copyOf(entrant.stats), hits,
                    entrant.damageDealt, entrant.damageTaken, deadlines.remaining(entrant.uuid, now), entrant.timePlayed());
        }).toList();
        return new Saved(resultId, ticks - startedAt, entrants);
    }

    void restore(Saved saved) {
        resultId = java.util.Objects.requireNonNull(saved.resultId());
        ticks = saved.elapsedTicks();
        startedAt = 0;
        started = true;
        long now = System.nanoTime();
        for (SavedEntrant entry : saved.entrants()) {
            var entrant = new Entrant(entry.uuid(), entry.name());
            entrant.state = entry.state() == ALIVE ? DISCONNECTED : entry.state();
            entrant.stats.putAll(entry.stats());
            entrant.hits.putAll(entry.hits());
            entrant.damageDealt = entry.damageDealt();
            entrant.damageTaken = entry.damageTaken();
            entrant.playedTicks = entry.playedTicks();
            if (entrant.state == DISCONNECTED) entrant.playedAt = ticks;
            roster.put(entrant.uuid, entrant);
            if (entrant.state == DISCONNECTED) {
                long remaining = entry.state() == ALIVE ? rules.number(Rule.DQ) * 1_000_000_000L : entry.remainingNanos();
                deadlines.restore(entrant.uuid, now, remaining);
            }
        }
    }

    record Saved(UUID resultId, long elapsedTicks, List<SavedEntrant> entrants) {}
    record SavedEntrant(UUID uuid, String name, Participant.State state, Map<String, Long> stats, Map<UUID, Long> hits,
                        double damageDealt, double damageTaken, long remainingNanos, long playedTicks) {}

    /** Drives the active phase. The owning match registers the tick callback. */
    public void tick() {
        ticks++;
        if (ticks % 20 == 0) publishSlots();
        phase.onTick(++phaseTicks);
    }

    @Override public Plugin plugin() { return plugin; }
    @Override public GameDefinition definition() { return definition; }
    @Override public String mode() {
        String rulesMode = rules.modeId();
        return rulesMode.equals("solo") && api.context().setting("game.mode").filter("modern"::equals).isPresent()
                ? "modern" : rulesMode;
    }
    @Override public Phase currentPhase() { return phase; }
    @Override public GameState state() { return phase == null ? GAME_STATE_UNSPECIFIED : phase.gameState(); }
    @Override public long phaseTicks() { return phaseTicks; }
    @Override public Collection<Participant> participants() { return List.copyOf(roster.values()); }
    @Override public Collection<Participant> alive() { return roster.values().stream().filter(WinnerDecider::active).<Participant>map(p -> p).toList(); }
    /** Number of entrants alive or in disconnect grace, without copying the roster. */
    public int contenders() {
        int count = 0;
        for (Entrant entrant : roster.values()) {
            if (WinnerDecider.active(entrant)) count++;
        }
        return count;
    }

    @Override public Optional<Participant> participant(UUID uuid) { return Optional.ofNullable(roster.get(uuid)); }
    @Override public UhcTeams teams() { return teams; }
    @Override public boolean tournamentReady() { return tournament.ready(); }

    boolean confirmTournamentArrival(Arrival arrival) { return tournament.confirm(arrival); }
    void tournamentDeparture(UUID player) { tournament.disconnected(player); }
    @Override public SpectatorService spectators() { return spectators; }

    @Override
    public void transition(Phase next) {
        if (dispatchingEnd || (ended && next.gameState() != GAME_STATE_ENDING)) return;
        if (next.gameState() == GAME_STATE_ENDING) pendingPhases.clear();
        pendingPhases.addLast(next);
        if (switchingPhase) return;
        switchingPhase = true;
        try {
            while (!pendingPhases.isEmpty()) switchPhase(pendingPhases.removeFirst());
        } finally {
            pendingPhases.clear();
            switchingPhase = false;
        }
    }

    private void switchPhase(Phase next) {
        Phase previous = phase;
        if (previous != null) {
            try {
                previous.onExit();
            } finally {
                previous.listeners().forEach(HandlerList::unregisterAll);
                phase = null;
            }
        }
        if (ended && !pendingPhases.isEmpty()) next = pendingPhases.removeFirst();
        if (ended && next.gameState() != GAME_STATE_ENDING) return;
        phase = next;
        phaseTicks = 0;
        next.listeners().forEach(listener -> Bukkit.getPluginManager().registerEvents(listener, plugin));
        api.status().gameState(state());
        publishSlots();
        next.onEnter();
        if (ended && next.gameState() != GAME_STATE_ENDING) return;

        boolean begins = !started && next.gameState() == GAME_STATE_IN_GAME;
        if (begins) {
            started = true;
            startedAt = ticks;
            resultId = UUID.randomUUID();
            roster.values().stream().filter(WinnerDecider::active).forEach(Entrant::beginPlaying);
            plugin.getLogger().info("Started UHC match " + resultId);
        }
        new PhaseChangeEvent(this, previous, next).callEvent();
        if (begins && !ended) new GameStartEvent(this).callEvent();
    }

    @Override
    public Participant join(Player player) {
        UUID id = player.getUniqueId();
        Entrant entrant = roster.computeIfAbsent(id, ignored -> new Entrant(player));
        if (entrant.state == ALIVE && !ended) {
            spectators.syncViewer(player);
        } else if (!ended && entrant.state == DISCONNECTED && !deadlines.expired(id, System.nanoTime())) {
            activate(player, entrant);
        } else if (entrant.state == SPECTATING && tournament.plays(id) && openForAdmission() && contenders() < rules.maxPlayers()) {
            activate(player, entrant);
        } else {
            spectators.makeSpectator(player);
        }
        return entrant;
    }

    private void activate(Player player, Entrant entrant) {
        deadlines.clear(entrant.uuid);
        if (started && entrant.state != DISCONNECTED) entrant.beginPlaying();
        entrant.state = ALIVE;
        spectators.remove(player);
        publishSlots();
        new ParticipantJoinEvent(this, entrant).callEvent();
    }

    /** Admits a spectator after the start, or restores an eliminated entrant. */
    public boolean admit(Player player, boolean revive) {
        Entrant entrant = roster.computeIfAbsent(player.getUniqueId(), ignored -> new Entrant(player));
        if (!tournament.plays(player.getUniqueId()) || ended || (revive ? entrant.state != ELIMINATED : entrant.state != SPECTATING)
                || (!revive && contenders() >= rules.maxPlayers())) {
            return false;
        }
        activate(player, entrant);
        return true;
    }

    /** Records departure, using deadlines only after entrants have locked for scatter. */
    public void quit(Player player, boolean matchLocked) {
        UUID id = player.getUniqueId();
        Entrant entrant = roster.get(id);
        spectators.remove(player);
        if (entrant == null) return;
        if (entrant.state == SPECTATING || (!matchLocked && !ended)) {
            roster.remove(id);
            teams.leave(id);
        } else if (entrant.state == ALIVE && !ended) {
            entrant.state = DISCONNECTED;
            deadlines.disconnect(id, System.nanoTime(), rules.number(Rule.DQ));
        }
        publishSlots();
    }

    /** Participants whose offline grace has expired. */
    public List<UUID> expiredDisconnects() { return deadlines.expired(System.nanoTime()); }

    /** Whether a player is alive or waiting to reconnect. */
    public boolean inContention(UUID id) {
        Entrant entrant = roster.get(id);
        return entrant != null && WinnerDecider.active(entrant);
    }

    /** Whether a player is currently active on the server. */
    public boolean active(UUID id) {
        Entrant entrant = roster.get(id);
        return entrant != null && entrant.state == ALIVE;
    }

    /** Records fractional damage and recent attackers for elimination credit. */
    public void damage(UUID victim, UUID attacker, double amount) {
        Entrant target = roster.get(victim);
        if (target == null || !WinnerDecider.active(target) || amount <= 0) return;
        target.damageTaken += amount;
        if (attacker != null && !victim.equals(attacker) && roster.containsKey(attacker)) {
            Entrant source = roster.get(attacker);
            target.hits.remove(attacker);
            target.hits.put(attacker, ticks);
            source.damageDealt += amount;
        }
    }

    /** Current UHC kill credit, shared with the loot event before elimination clears damage history. */
    public Optional<Participant> creditedKiller(UUID victim) {
        Entrant entrant = roster.get(victim);
        if (entrant == null) return Optional.empty();
        return recentAttackers(entrant).stream().findFirst().flatMap(this::participant);
    }

    private List<UUID> recentAttackers(Entrant entrant) {
        return entrant.hits.reversed().entrySet().stream()
                .filter(entry -> ticks - entry.getValue() <= KILL_CREDIT_TICKS)
                .map(Map.Entry::getKey).toList();
    }

    @Override
    public void eliminate(Participant participant, EliminationCause cause) {
        Entrant entrant = roster.get(participant.uuid());
        if (entrant != participant || ended || !WinnerDecider.active(entrant)) return;
        entrant.stopPlaying();
        entrant.state = ELIMINATED;
        deadlines.clear(entrant.uuid);
        stat(entrant.uuid, "deaths", 1);
        Optional<Participant> killer = Optional.empty();
        if (cause != EliminationCause.DISQUALIFIED && cause != EliminationCause.DISCONNECTED) {
            List<UUID> attackers = recentAttackers(entrant);
            if (!attackers.isEmpty()) {
                killer = participant(attackers.getFirst());
                stat(attackers.getFirst(), "kills", 1);
                attackers.subList(1, attackers.size()).forEach(id -> stat(id, "assists", 1));
            }
        }
        entrant.hits.clear();
        entrant.player().filter(p -> !p.isDead()).ifPresent(spectators::makeSpectator);
        publishSlots();
        new ParticipantEliminatedEvent(this, entrant, cause, killer).callEvent();
    }

    @Override
    public void stat(UUID player, String key, long delta) {
        Entrant entrant = roster.get(player);
        if (!ended && entrant != null && entrant.state != SPECTATING) {
            entrant.stats.merge(key, delta, Long::sum);
        }
    }

    @Override
    public void end(Collection<Participant> winners) {
        end(winners, true);
    }

    void abort() {
        end(List.of(), false);
    }

    private void end(Collection<Participant> winners, boolean completed) {
        if (ended) return;
        boolean reportable = completed && started && roster.values().stream().filter(p -> p.state != SPECTATING).count() >= 2;
        List<Participant> awarded = winners.stream().distinct()
                .filter(p -> roster.get(p.uuid()) == p && p.state() != SPECTATING).toList();
        awarded.forEach(p -> stat(p.uuid(), "wins", 1));
        ended = true;
        roster.values().forEach(Entrant::stopPlaying);
        pendingPhases.clear();
        publishSlots();
        var result = MatchResult.newBuilder().setGameType(definition.id()).setMode(mode())
                .setDurationSeconds(started ? (ticks - startedAt) / 20 : 0);
        for (Entrant entrant : roster.values()) {
            if (entrant.state == SPECTATING) continue;
            result.addParticipants(entrant.ref());
            if (reportable && !rules.enabled(Rule.STATELESS)) {
                var deltas = StatDeltas.newBuilder().putAllDeltas(entrant.stats)
                        .putDeltas("damage_dealt", (long) entrant.damageDealt)
                        .putDeltas("damage_taken", (long) entrant.damageTaken)
                        .putDeltas("seconds_played", entrant.timePlayed() / 20)
                        .putDeltas("matches_played", 1);
                if (started) {
                    deltas.putDeltas("games_played", 1);
                    if (!awarded.isEmpty() && !awarded.contains(entrant)) deltas.putDeltas("losses", 1);
                }
                result.putStats(entrant.uuid.toString(), deltas.build());
            }
        }
        awarded.forEach(p -> result.addWinners(roster.get(p.uuid()).ref()));
        if (resultId != null) result.setResultId(resultId.toString());
        MatchResult report = result.build();
        if (reportable) outbox.submit(report);
        dispatchingEnd = true;
        try {
            new GameEndEvent(this, awarded, report).callEvent();
        } finally {
            dispatchingEnd = false;
            if (state() != GAME_STATE_ENDING) onEnding.accept(awarded);
        }
    }

    @Override
    public void recycle(Duration delay) {
        if (recycleRequested) return;
        recycleRequested = true;
        outbox.flush(() -> shutdown(delay));
    }

    /** Keeps an unacknowledged result recoverable in the server log on disable. */
    void logPendingResult() {
        outbox.logPending("UHC disabled before match result was acknowledged");
    }

    private void shutdown(Duration delay) {
        if (api.standalone()) {
            Bukkit.getScheduler().runTaskLater(plugin, (Runnable) Bukkit::shutdown, Math.ceilDiv(delay.toMillis(), 50L));
            return;
        }
        requestShutdown(delay);
    }

    private void requestShutdown(Duration delay) {
        api.status().requestShutdown("UHC match ended", delay).whenComplete((ignored, error) -> {
            if (error == null) return;
            plugin.getLogger().warning("Could not recycle UHC server: " + error.getMessage());
            if (plugin.isEnabled()) Bukkit.getScheduler().runTaskLater(plugin, () -> requestShutdown(delay), 100L);
        });
    }

    private boolean openForAdmission() {
        return !ended && phase != null && (state() == GAME_STATE_WAITING
                || phase.id().equals(UhcStage.COUNTDOWN.id()) || phase.id().equals(UhcStage.PREPARING.id()))
                && !api.status().drainRequested();
    }

    private void publishSlots() {
        int slots = advertised && openForAdmission() ? Math.max(0, rules.maxPlayers() - contenders()) : 0;
        if (slots != publishedSlots) {
            api.status().openSlots(slots);
            publishedSlots = slots;
        }
    }

    private final class Entrant implements Participant {
        private final UUID uuid;
        private final String name;
        private final Map<String, Long> stats = new LinkedHashMap<>();
        private final LinkedHashMap<UUID, Long> hits = new LinkedHashMap<>();
        private State state = SPECTATING;
        private double damageDealt;
        private double damageTaken;
        private long playedAt = -1;
        private long playedTicks;

        private Entrant(Player player) {
            this(player.getUniqueId(), player.getName());
        }

        private Entrant(UUID uuid, String name) {
            this.uuid = uuid;
            this.name = name;
        }

        @Override public UUID uuid() { return uuid; }
        @Override public String name() { return name; }
        @Override public Optional<Player> player() {
            return state == DISCONNECTED ? Optional.empty() : Optional.ofNullable(Bukkit.getPlayer(uuid));
        }
        @Override public State state() { return state; }
        @Override public Optional<us.jcedeno.nexus.game.team.Team> team() { return teams.teamOf(uuid); }
        @Override public int kills() { return Math.toIntExact(stats.getOrDefault("kills", 0L)); }

        @Override public long stat(String key) {
            return switch (key) {
                case "damage_dealt" -> (long) damageDealt;
                case "damage_taken" -> (long) damageTaken;
                case "seconds_played" -> timePlayed() / 20;
                case "matches_played", "games_played" -> started && state != SPECTATING ? 1 : 0;
                default -> stats.getOrDefault(key, 0L);
            };
        }

        private void beginPlaying() { playedAt = ticks; }

        private long timePlayed() { return playedTicks + (playedAt < 0 ? 0 : ticks - playedAt); }

        private void stopPlaying() {
            playedTicks = timePlayed();
            playedAt = -1;
        }

        private PlayerRef ref() { return PlayerRef.newBuilder().setUuid(uuid.toString()).setName(name).build(); }
    }
}
