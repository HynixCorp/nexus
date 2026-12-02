package us.jcedeno.nexus.game;

import java.time.Duration;
import java.util.*;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.event.*;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.participant.Participant.State;
import us.jcedeno.nexus.game.phase.*;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.game.assignment.TournamentRoster;
import us.jcedeno.nexus.game.spectator.*;
import us.jcedeno.nexus.game.team.*;
import us.jcedeno.nexus.proto.v1.*;

/** One main-thread match. Gameplay phases decide when deaths count as eliminations. */
final class DefaultGameSession implements GameSession, Listener {
    private final JavaPlugin plugin;
    private final GameDefinition definition;
    private final NexusApi api;
    private final String mode;
    private final int capacity;
    private final long grace;
    private final long shutdownRetryTicks;
    private record Expiry(SessionPlayer player, long tick) {}
    private final PriorityQueue<Expiry> expiries = new PriorityQueue<>(Comparator.comparingLong(Expiry::tick));
    private final Map<UUID, SessionPlayer> roster = new LinkedHashMap<>();
    private final DefaultSpectatorService spectators;
    private final DefaultTeamService teams;
    private final TournamentRoster tournament;
    private MatchAssignments tournamentAssignments;
    private final PhaseDriver phases;
    private final HitHistory hits;
    private final GameMessages messages;
    private long tick;
    private long startedAt;
    private boolean started, ended, recycling;
    private final MatchResultOutbox outbox;
    private UUID resultId;
    private boolean dispatchingEnd;
    private int publishedSlots = -1;

    DefaultGameSession(JavaPlugin plugin, GameDefinition definition) {
        this(plugin, definition, Map.of());
    }

    DefaultGameSession(JavaPlugin plugin, GameDefinition definition, Map<String, String> teamModeAliases) {
        this.plugin = plugin;
        this.definition = definition;
        api = Bukkit.getServicesManager().load(NexusApi.class);
        GameSettings settings = GameSettings.of(this);
        tournament = new TournamentRoster(api == null ? null : api.context());
        mode = settings.string("game.mode", definition.modes().isEmpty() ? "solo" : definition.modes().getFirst());
        int limit = api == null ? definition.maxPlayers() : api.context().maxPlayers();
        capacity = settings.integer("game.max-players", definition.maxPlayers(), 1,
            limit > 0 ? Math.min(limit, definition.maxPlayers()) : definition.maxPlayers());
        grace = 20L * settings.integer("game.disconnect-grace-seconds", 60, 0, 86400);
        shutdownRetryTicks = 20L * settings.integer("game.shutdown-retry-seconds", 5, 1, 300);
        outbox = api == null ? null : new MatchResultOutbox(plugin, api.status(),
            settings.integer("game.result-flush-seconds", 30, 0, Integer.MAX_VALUE));
        hits = new HitHistory(20L * settings.integer("game.kill-credit-seconds", 10, 0, 3600));
        teams = new DefaultTeamService(teamModeAliases.getOrDefault(mode, mode), () -> alive().stream().map(Participant::uuid).toList(),
            id -> participant(id).map(DefaultGameSession::inContention).orElse(false));
        teams.friendlyFire(settings.bool("game.friendly-fire", false));
        spectators = new DefaultSpectatorService(plugin);
        messages = new GameMessages(plugin);
        phases = new PhaseDriver(listener -> Bukkit.getPluginManager().registerEvents(listener, plugin),
            HandlerList::unregisterAll, this::changed);
    }

    void start(Phase first) {
        if (tournament.configured()) {
            tournamentAssignments = MatchAssignments.listen(plugin, api.context(), mode, tournament::confirm);
        } else {
            new TeamControls(this).install(plugin);
        }
        transition(first);
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getOnlinePlayers().forEach(this::join);
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1, 1);
        if (api != null) api.status().metadata("mode", mode);
    }

    private void changed(Phase previous, Phase next) {
        if (api != null) api.status().gameState(next.gameState());
        updateSlots();
        boolean begins = !started && state() == GameState.GAME_STATE_IN_GAME;
        if (begins) {
            started = true;
            startedAt = System.nanoTime();
            ensureResultId();
            assignTournamentTeams();
            teams.autoAssign();
        }
        new PhaseChangeEvent(this, previous, next).callEvent();
        if (begins && !ended && phases.current() == next) new GameStartEvent(this).callEvent();
    }

    private boolean accepting() {
        return !ended && (api == null || !api.status().drainRequested()) &&
            (state() == GameState.GAME_STATE_WAITING || state() == GameState.GAME_STATE_STARTING);
    }

    private void updateSlots() {
        if (api == null) return;
        int slots = accepting() ? Math.max(0, capacity - (int) roster.values().stream().filter(DefaultGameSession::inContention).count()) : 0;
        if (slots != publishedSlots) {
            api.status().openSlots(slots);
            publishedSlots = slots;
        }
    }

    private static boolean inContention(Participant p) {
        return p.state() == State.ALIVE || p.state() == State.DISCONNECTED;
    }

    void tick() {
        tick++;
        while (!expiries.isEmpty() && expiries.element().tick() <= tick) {
            var expiry = expiries.remove();
            var player = expiry.player();
            if (!ended && player.state == State.DISCONNECTED && player.deadline == expiry.tick()) expire(player);
        }
        if (tick % 20 == 0) updateSlots();
        phases.tick();
    }

    private void expire(SessionPlayer player) {
        if (started) eliminate(player, EliminationCause.DISCONNECTED);
        else {
            teams.leave(player.uuid());
            player.state = State.ELIMINATED;
            roster.remove(player.uuid());
            updateSlots();
        }
    }

    public JavaPlugin plugin() { return plugin; }
    public GameDefinition definition() { return definition; }
    public int capacity() { return capacity; }
    public String mode() { return mode; }
    public GameState state() { return currentPhase() == null ? GameState.GAME_STATE_UNSPECIFIED : currentPhase().gameState(); }
    public Phase currentPhase() { return phases.current(); }
    private static void requireMainThread() {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Session mutation off server thread");
    }

    public void transition(Phase next) {
        requireMainThread();
        if (ended && next.gameState() != GameState.GAME_STATE_ENDING) throw new IllegalStateException("match has ended");
        if (!dispatchingEnd) phases.transition(next);
    }
    public long phaseTicks() { return phases.ticks(); }
    public Collection<Participant> participants() { return List.copyOf(roster.values()); }
    public Collection<Participant> alive() { return roster.values().stream().filter(DefaultGameSession::inContention).<Participant>map(p -> p).toList(); }
    public Optional<Participant> participant(UUID uuid) { return Optional.ofNullable(roster.get(uuid)); }
    public TeamService teams() { return teams; }
    @Override public boolean tournamentReady() { return tournament.ready(); }
    @Override public void assignTournamentTeams() { tournament.assign(teams); }
    public SpectatorService spectators() { return spectators; }

    public Participant join(Player player) {
        requireMainThread();
        UUID id = player.getUniqueId();
        var p = roster.get(id);
        if (p != null && p.state == State.ALIVE && !ended) {
            spectators.syncViewer(player);
            return p;
        }
        boolean restore = p != null && p.state == State.DISCONNECTED && !ended;
        boolean admit = (p == null || p.state == State.SPECTATING) && tournament.plays(id) && accepting() && alive().size() < capacity;
        if (p == null) {
            p = new SessionPlayer(player, teams, State.SPECTATING);
            roster.put(id, p);
        }
        if (restore || admit) {
            p.state = State.ALIVE;
            spectators.remove(player);
            if (!ended && p.state == State.ALIVE) new ParticipantJoinEvent(this, p).callEvent();
        } else spectators.makeSpectator(player);
        updateSlots();
        return p;
    }

    @EventHandler(priority = EventPriority.LOWEST) public void onJoin(PlayerJoinEvent event) { join(event.getPlayer()); }
    @EventHandler public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        tournament.disconnected(player.getUniqueId());
        var p = roster.get(player.getUniqueId());
        spectators.remove(player);
        if (p == null) return;
        if (p.state == State.SPECTATING) roster.remove(p.uuid());
        else if (p.state == State.ALIVE && !ended) {
            p.state = State.DISCONNECTED;
            p.deadline = tick + grace;
            if (grace == 0) expire(p);
            else expiries.add(new Expiry(p, p.deadline));
        }
        updateSlots();
    }

    @EventHandler public void onDisable(PluginDisableEvent event) {
        if (!plugin.equals(event.getPlugin())) return;
        if (tournamentAssignments != null) tournamentAssignments.close();
        if (outbox != null) outbox.logPending("Plugin disabled with unacknowledged match result");
        if (api != null) api.status().openSlots(0);
        try {
            phases.close();
        } finally {
            Bukkit.getOnlinePlayers().forEach(spectators::remove);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void protectTeam(EntityDamageByEntityEvent e) {
        if (!(e.getDamageSource().getCausingEntity() instanceof Player attacker) || !(e.getEntity() instanceof Player target)) return;
        if (!attacker.equals(target) && !teams.friendlyFire() && teams.teamOf(attacker.getUniqueId())
                .map(t -> t.members().contains(target.getUniqueId())).orElse(false)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void recordHit(EntityDamageByEntityEvent e) {
        if (state() != GameState.GAME_STATE_IN_GAME || e.getFinalDamage() <= 0 || !(e.getEntity() instanceof Player victim)
            || !(e.getDamageSource().getCausingEntity() instanceof Player source)) return;
        recordCombat(source, victim, e.getFinalDamage());
    }

    @Override public void recordKnockback(Player attacker, Player victim) {
        requireMainThread();
        recordCombat(attacker, victim, 0);
    }

    @Override public List<UUID> consumeHitHistory(UUID victim) {
        requireMainThread();
        return hits.consume(victim, tick);
    }

    private void recordCombat(Player source, Player victim, double amount) {
        if (state() != GameState.GAME_STATE_IN_GAME || ended) return;
        var attacker = roster.get(source.getUniqueId());
        var target = roster.get(victim.getUniqueId());
        if (attacker == null || target == null || attacker == target
            || attacker.state != State.ALIVE || target.state != State.ALIVE) return;
        hits.record(target.uuid(), attacker.uuid(), tick);
        double damage = attacker.damage + amount;
        long whole = (long) damage;
        attacker.damage = damage - whole;
        if (whole > 0) stat(attacker.uuid(), "damage_dealt", whole);
    }

    public void eliminate(Participant participant, EliminationCause cause) {
        requireMainThread();
        var victim = roster.get(participant.uuid());
        if (victim != participant || !inContention(victim) || ended) return;
        victim.state = State.ELIMINATED;
        stat(victim.uuid(), "deaths", 1);
        var attackers = hits.consume(victim.uuid(), tick);
        Optional<Participant> killer = Optional.empty();
        if (!attackers.isEmpty() && cause != EliminationCause.DISQUALIFIED) {
            killer = participant(attackers.getFirst());
            stat(attackers.getFirst(), "kills", 1);
            for (UUID id : attackers.subList(1, attackers.size())) stat(id, "assists", 1);
        }
        victim.player().ifPresent(spectators::makeSpectator);
        updateSlots();
        if (ended) return; // Switching game mode can synchronously end the match.
        messages.death(victim.name(), killer.map(Participant::name));
        new ParticipantEliminatedEvent(this, victim, cause, killer).callEvent();
    }

    public void stat(UUID player, String key, long delta) {
        requireMainThread();
        var p = roster.get(player);
        if (!ended && p != null && p.state != State.SPECTATING) p.stats.merge(key, delta, Long::sum);
    }

    private PlayerRef ref(Participant p) {
        return PlayerRef.newBuilder().setUuid(p.uuid().toString()).setName(p.name()).build();
    }

    private UUID ensureResultId() {
        if (resultId == null) {
            resultId = UUID.randomUUID();
            plugin.getLogger().info("Match result id for " + definition.id() + ": " + resultId);
        }
        return resultId;
    }

    public void end(Collection<Participant> winners) {
        requireMainThread();
        if (ended) return;
        var awarded = winners.stream().distinct().filter(p -> roster.get(p.uuid()) == p && p.state() != State.SPECTATING).toList();
        for (var p : awarded) stat(p.uuid(), "wins", 1);
        ended = true;
        var result = MatchResult.newBuilder().setResultId(ensureResultId().toString()).setGameType(definition.id()).setMode(mode)
            .setDurationSeconds(started ? Duration.ofNanos(System.nanoTime() - startedAt).toSeconds() : 0);
        for (var p : roster.values()) {
            if (p.state == State.SPECTATING) continue;
            result.addParticipants(ref(p)).putStats(p.uuid().toString(), StatDeltas.newBuilder().putAllDeltas(p.stats).build());
        }
        awarded.forEach(p -> result.addWinners(ref(p)));
        MatchResult report = result.build();
        if (outbox != null) outbox.submit(report);
        dispatchingEnd = true;
        try {
            new GameEndEvent(this, awarded, report).callEvent();
        } finally {
            dispatchingEnd = false;
            phases.supersede(new EndingPhase(this, awarded));
        }
    }

    public void recycle(Duration delay) {
        requireMainThread();
        if (delay.isNegative() || delay.compareTo(Duration.ofSeconds(Integer.MAX_VALUE)) > 0)
            throw new IllegalArgumentException("invalid recycle delay");
        if (recycling) return;
        recycling = true;
        // A listener may request recycle before another listener ends the same match.
        if (!ended) Bukkit.getScheduler().runTask(plugin, () -> flushThenRecycle(delay));
        else flushThenRecycle(delay);
    }

    private void flushThenRecycle(Duration delay) {
        if (outbox == null) shutdown(delay);
        else outbox.flush(() -> shutdown(delay));
    }

    private void shutdown(Duration delay) {
        if (api == null || api.standalone()) {
            Bukkit.getScheduler().runTaskLater(plugin, (Runnable) Bukkit::shutdown, Math.ceilDiv(delay.toMillis(), 50L));
        } else {
            requestShutdown(delay);
        }
    }

    private void requestShutdown(Duration delay) {
        api.status().requestShutdown("match ended", delay).whenComplete((ignored, failure) -> {
            if (failure == null) return;
            plugin.getLogger().log(Level.WARNING, "Shutdown request failed; retrying while the game is enabled", failure);
            if (plugin.isEnabled()) Bukkit.getScheduler().runTaskLater(plugin, () -> requestShutdown(delay), shutdownRetryTicks);
        });
    }

}
