package us.jcedeno.nexus.uhc.match;

import static us.jcedeno.nexus.uhc.config.Rule.*;
import static us.jcedeno.nexus.uhc.match.UhcStage.COUNTDOWN;
import static us.jcedeno.nexus.uhc.match.UhcStage.ENDING;
import static us.jcedeno.nexus.uhc.match.UhcStage.GRACE;
import static us.jcedeno.nexus.uhc.match.UhcStage.LOBBY;
import static us.jcedeno.nexus.uhc.match.UhcStage.PREPARING;
import static us.jcedeno.nexus.uhc.match.UhcStage.SCATTER;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.Optional;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.plugin.Plugin;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.uhc.combat.GoldenHeads;
import us.jcedeno.nexus.uhc.combat.UhcDeathLootEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.team.Team;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.uhc.combat.CombatBodies;
import us.jcedeno.nexus.uhc.combat.PlayerSnapshot;
import us.jcedeno.nexus.uhc.config.Rule;
import us.jcedeno.nexus.uhc.config.HostPresets;
import us.jcedeno.nexus.uhc.config.UhcSettings;
import us.jcedeno.nexus.uhc.scenario.ScenarioContext;
import us.jcedeno.nexus.uhc.scenario.ScenarioManager;
import us.jcedeno.nexus.uhc.scenario.UhcPlayerReadyEvent;
import us.jcedeno.nexus.uhc.scenario.impl.Moles;
import us.jcedeno.nexus.uhc.scenario.impl.TrialRun;
import us.jcedeno.nexus.uhc.scenario.impl.UhcRun;
import us.jcedeno.nexus.uhc.team.Backpacks;
import us.jcedeno.nexus.uhc.ui.Announcer;
import us.jcedeno.nexus.uhc.ui.UhcText;
import us.jcedeno.nexus.uhc.world.MatchWorlds;
import us.jcedeno.nexus.uhc.world.ScatterBatch;
import us.jcedeno.nexus.uhc.world.ScatterGeometry.Point;
import us.jcedeno.nexus.uhc.world.ScatterSearch;
import us.jcedeno.nexus.uhc.world.WorldJournal;
import us.jcedeno.nexus.uhc.world.WorldPreparation;
import us.jcedeno.nexus.game.assignment.MatchAssignments;

/** Owns UHC gameplay from lobby admission through world cleanup. */
public final class UhcMatch implements ScenarioContext, AutoCloseable {
    private static final GameDefinition DEFINITION = new GameDefinition("uhc", "<red>Ultra Hardcore", 2, 300,
            List.of("solo", "modern", "duos", "teams-3", "teams-4", "teams-5", "teams-6", "teams-7", "teams-8",
                    "teams-9", "teams-10", "red-vs-blue"));
    private final Plugin plugin;
    private final NexusApi api;
    private final World lobby;
    private final UhcText text;
    private final Announcer announcer;
    private final UhcSession session;
    private final ScenarioManager scenarios;
    private final QueuedParties parties = new QueuedParties();
    private final MatchAssignments assignments;
    private final CombatBodies bodies;
    private final GoldenHeads heads;
    private final Backpacks backpacks = new Backpacks();
    private final Set<UUID> paused = new HashSet<>();
    private final Set<UUID> frozen = new HashSet<>();
    private final Set<UUID> equipped = new HashSet<>();
    private final Set<UUID> moderators = new HashSet<>();
    private final Set<UUID> guests = new HashSet<>();
    private final Set<String> whitelist = new HashSet<>();
    private final Map<UUID, PlayerSnapshot> deathSnapshots = new HashMap<>();
    private final Map<UUID, Arrival> arrivals = new HashMap<>();
    private final BossBar bar = BossBar.bossBar(Component.empty(), 0, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);
    private final HostPresets presets;
    private final CheckpointStore checkpoints;
    private final WorldJournal journal;
    private final MatchTimings tickTimings = new MatchTimings();
    private final MatchTimings arrivalTimings = new MatchTimings();
    private final MatchTimings secondTimings = new MatchTimings();
    private final MatchTimings hudTimings = new MatchTimings();
    private final MatchTimings checkpointTimings = new MatchTimings();
    private static final long DIRTY_CHECKPOINT_TICKS = 100;
    private long slowTickLoggedAt;
    private long checkpointedAt;
    private final String owner;
    private UhcSettings rules;
    private UhcSettings lobbyRules;
    private UhcStage stage = LOBBY;
    private MatchWorlds worlds;
    private WorldPreparation preparation;
    private ScatterBatch scatter;
    private MatchClock clock;
    private long matchTicks;
    private long countdownTicks;
    private boolean pvp;
    private boolean whitelistOn;
    private boolean cleaned;
    private boolean announceResult = true;
    private boolean preparationCancelled;
    private boolean autoStartPaused;
    private boolean checkpointDirty;
    private boolean recovered;

    /** Reads platform ownership and activates the configured UHC scenarios. */
    public UhcMatch(Plugin plugin, NexusApi api, UhcSettings settings) {
        this.plugin = plugin;
        this.api = api;
        rules = settings;
        text = new UhcText(api.messages());
        announcer = new Announcer(plugin.getConfig(), text, () -> rules, plugin.getLogger());
        lobby = Bukkit.getWorlds().getFirst();
        lobby.setGameRule(org.bukkit.GameRules.SPAWN_MOBS, false);
        lobby.setGameRule(org.bukkit.GameRules.LOCATOR_BAR, false);
        presets = new HostPresets(plugin.getDataFolder().toPath().resolve("presets"));
        checkpoints = new CheckpointStore(plugin.getDataFolder().toPath().resolve("match-checkpoint.json"), plugin.getLogger());
        journal = new WorldJournal(plugin.getDataFolder().toPath().resolve("match-worlds.txt"), plugin.getLogger());
        owner = api.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME
                ? api.context().ownerUuid().orElse("") : "";
        whitelistOn = rules.enabled(WHITELIST);
        session = new UhcSession(plugin, api, rules, DEFINITION, this::endNormally);
        assignments = !api.standalone() && api.context().kind() == ServerKind.SERVER_KIND_MINIGAME
            ? MatchAssignments.listen(plugin, api.context(), api.context().setting("game.mode").orElse(session.mode()),
                arrival -> {
                    if (!stage.locked() && session.confirmTournamentArrival(arrival)) parties.arrive(arrival);
                })
            : null;
        bodies = new CombatBodies();
        heads = new GoldenHeads(this);
        scenarios = new ScenarioManager(this);
        try {
            scenarios.select(rules.value(SCENARIOS));
        } catch (IllegalArgumentException failure) {
            plugin.getLogger().warning("Could not apply uhc.scenarios: " + failure.getMessage());
        }
    }

    /**
     * Opens the lobby or resumes the local in-progress match. A checkpoint that cannot be read, or that already
     * failed {@code resume-attempts} consecutive boots, is moved aside and the lobby opens. A recovery that fails
     * after it began changing the server is moved aside too, and the instance is recycled for a clean boot.
     */
    public void start() {
        MatchCheckpoint checkpoint = null;
        try {
            checkpoint = checkpoints.load();
        } catch (java.io.IOException | RuntimeException failure) {
            abandon("it cannot be read", failure);
        }
        if (checkpoint != null) {
            int limit = rules.number(RESUME_ATTEMPTS);
            if (limit == 0) {
                abandon("resume-attempts is 0", null);
                checkpoint = null;
            } else if (checkpoints.recordAttempt() > limit) {
                abandon("the previous " + limit + " recovery attempts did not reach a new checkpoint", null);
                checkpoint = null;
            }
        }
        List<String> owned = List.of();
        if (checkpoint == null) {
            switchTo(LOBBY);
        } else {
            try {
                restore(checkpoint);
            } catch (RuntimeException failure) {
                abandon("recovery failed", failure);
                // Leave the half-restored worlds loaded and on disk; this process is about to stop.
                worlds = null;
                stage = LOBBY;
                if (api.standalone()) Bukkit.shutdown();
                else api.status().requestShutdown("UHC recovery failed", Duration.ZERO);
                throw new IllegalStateException("Could not recover the UHC match; recycling this server", failure);
            }
            owned = checkpoint.world().dimensions().values().stream().map(MatchWorlds.Dimension::path).toList();
        }
        // Worlds from a match that crashed before its first checkpoint have no owner left.
        MatchWorlds.sweep(plugin, journal, owned);
        session.configure(rules);
        session.advertise(!whitelistOn);
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    /** Sets a checkpoint aside with its worlds left on disk, so an operator can still inspect or restore both. */
    private void abandon(String reason, Throwable failure) {
        java.nio.file.Path kept = checkpoints.quarantine();
        var retained = journal.release();
        plugin.getLogger().log(Level.SEVERE, "Not resuming the saved UHC match because " + reason + ". Checkpoint kept at "
                + (kept == null ? "its original path" : kept.getFileName()) + "; match worlds kept: "
                + (retained.isEmpty() ? "none" : String.join(", ", retained)), failure);
    }

    private void restore(MatchCheckpoint saved) {
        rules = rules.edit(saved.rules());
        session.configure(rules);
        whitelistOn = rules.enabled(WHITELIST);
        whitelist.addAll(saved.allowlist());
        scenarios.select(rules.value(SCENARIOS));
        worlds = MatchWorlds.restore(plugin, lobby, rules, journal, saved.world());
        matchTicks = saved.matchTicks();
        pvp = saved.pvp();
        clock = new MatchClock(rules);
        clock.advance(matchTicks);
        for (var step : rules.borderSteps().reversed()) {
            long remaining = 20L * (step.atSeconds() + step.durationSeconds()) - matchTicks;
            if (matchTicks >= 20L * step.atSeconds()) {
                if (remaining > 0) worlds.shrinkTicks(step.diameter(), remaining);
                break;
            }
        }
        session.restore(saved.session());
        session.teams().restore(saved.teams());
        saved.deaths().forEach((id, snapshot) -> deathSnapshots.put(id, PlayerSnapshot.from(snapshot, worlds)));
        backpacks.restore(saved.backpacks(), text.get(Bukkit.getConsoleSender(), "menu.backpack"));
        scenarios.restore(saved.scenarios());
        guests.addAll(saved.staff().guests());
        frozen.addAll(saved.staff().frozen());
        saved.inventories().forEach((id, inventory) -> {
            PlayerSnapshot snapshot = PlayerSnapshot.from(inventory.player(), worlds);
            var label = text.get(Bukkit.getConsoleSender(), "combat.body", "player", inventory.player().name());
            bodies.restore(id, snapshot, inventory.health(), inventory.body() && rules.enabled(BODY), label);
        });
        recovered = true;
        switchTo(saved.stage());
        plugin.getLogger().info("Resumed UHC match " + saved.session().resultId() + " at " + elapsedSeconds() + "s");
    }

    /** Queues a fresh checkpoint after a significant gameplay change. */
    public void requestCheckpoint() { checkpointDirty = started(); }

    private void checkpoint() {
        if (!started() || session.state() != GameState.GAME_STATE_IN_GAME || rules.number(RESUME_ATTEMPTS) == 0) return;
        long start = System.nanoTime();
        var inventories = new HashMap<UUID, MatchCheckpoint.Inventory>();
        for (Participant participant : session.alive()) {
            UUID id = participant.uuid();
            CombatBodies.Recovery offline = bodies.snapshot(id);
            if (offline != null) {
                inventories.put(id, new MatchCheckpoint.Inventory(offline.snapshot().save(offline.location()),
                        offline.health(), bodies.hasBody(id)));
                continue;
            }
            Arrival arrival = arrivals.get(id);
            if (arrival != null && arrival.snapshot != null && !arrival.admit) {
                inventories.put(id, new MatchCheckpoint.Inventory(arrival.snapshot.save(arrival.destination),
                        arrival.health, false));
                continue;
            }
            participant.player().filter(player -> !player.isDead()).ifPresent(player -> {
                Location location = matchWorld(player.getWorld()) ? player.getLocation() : worlds.center();
                var snapshot = new PlayerSnapshot(player);
                inventories.put(id, new MatchCheckpoint.Inventory(snapshot.save(location), snapshot.health(), false));
            });
        }
        var deaths = new HashMap<UUID, PlayerSnapshot.Saved>();
        deathSnapshots.forEach((id, snapshot) -> deaths.put(id, snapshot.save(snapshot.location())));
        var preset = presetSnapshot();
        checkpoints.save(new MatchCheckpoint(MatchCheckpoint.VERSION, stage, matchTicks, pvp, preset.rules(),
                preset.allowlist(), worlds.snapshot(), session.snapshot(), session.teams().snapshot(),
                inventories, deaths, backpacks.snapshot(), scenarios.snapshot(),
                new MatchCheckpoint.Staff(Set.copyOf(guests), Set.copyOf(frozen))));
        checkpointTimings.add(System.nanoTime() - start);
        checkpointDirty = false;
        checkpointedAt = matchTicks;
    }

    @Override public Plugin plugin() { return plugin; }
    @Override public UhcSession session() { return session; }
    @Override public boolean started() { return stage.playing(); }
    @Override public boolean pvpEnabled() { return pvp && started(); }
    @Override public long elapsedSeconds() { return clock == null ? 0 : clock.elapsed(); }

    /** The next timed event while the match is in play. */
    public java.util.Optional<MatchClock.Milestone> nextMilestone() {
        return started() && clock != null ? clock.next() : java.util.Optional.empty();
    }

    /** The current immutable rule snapshot. */
    public UhcSettings rules() { return rules; }
    /** Access to the instance's named configurations. */
    public HostPresets presets() { return presets; }

    /** Captures all effective host settings, including runtime scenarios and the whitelist. */
    public HostPresets.Snapshot presetSnapshot() {
        var values = new EnumMap<Rule, String>(Rule.class);
        for (Rule rule : Rule.values()) values.put(rule, rules.value(rule));
        values.put(SCENARIOS, scenarios.selection());
        values.put(WHITELIST, Boolean.toString(whitelistOn));
        return new HostPresets.Snapshot(values, whitelist);
    }

    /** Validates a complete preset before changing the lobby. */
    public void applyPreset(HostPresets.Snapshot preset) {
        requireLobby();
        UhcSettings updated = rules.edit(preset.rules());
        applyRules(updated, true, true);
        whitelist.clear();
        whitelist.addAll(preset.allowlist());
    }
    /** Current UHC phase. */
    public UhcStage stage() { return stage; }
    /** Core services shared by the UI. */
    public NexusApi api() { return api; }
    /** UHC translation access. */
    @Override public UhcText text() { return text; }
    /** Registered UHC scenarios. */
    public ScenarioManager scenarios() { return scenarios; }
    /** Active match dimensions, or null before preparation. */
    public MatchWorlds worlds() { return worlds; }
    /** Lobby world spawn for staff and spectators before play. */
    public Location lobbySpawn() { return lobby.getSpawnLocation(); }
    /** The team backpack registry. */
    public Backpacks backpacks() { return backpacks; }
    /** The combat-body registry. */
    public CombatBodies bodies() { return bodies; }
    /** Whether the server owner or an authorized moderator can configure this match. */
    public boolean host(Player player) { return owner.equalsIgnoreCase(player.getUniqueId().toString()) || player.hasPermission("nexus.uhc.host"); }
    /** Whether a player can use moderation commands. */
    public boolean staff(Player player) {
        return host(player) || player.hasPermission("nexus.uhc.moderate") || guests.contains(player.getUniqueId());
    }

    /** Gives or removes temporary moderation access for one spectator. */
    public void guest(Player player, boolean enabled) {
        UUID id = player.getUniqueId();
        if (enabled) {
            if (stage.locked() && session.inContention(id)) throw new IllegalArgumentException("Guest staff cannot be contenders");
            if (!moderators.contains(id)) toggleModerator(player);
            guests.add(id);
        } else if (guests.remove(id) && !staff(player) && moderator(player)) {
            toggleModerator(player);
        }
        checkpointDirty = started();
    }

    /** Follows a participant with the camera, or returns it to free flight. */
    public void spectate(Player viewer, Player target) {
        if (!session.spectators().isSpectator(viewer)) throw new IllegalArgumentException("Spectator mode is required");
        viewer.setSpectatorTarget(null);
        if (target != null && playing(target)) {
            viewer.teleportAsync(target.getLocation()).thenAccept(moved -> {
                if (moved && viewer.isOnline() && session.spectators().isSpectator(viewer) && playing(target)) {
                    viewer.setSpectatorTarget(target);
                }
            });
        }
    }
    /** Whether a player has opted into spectator moderation. */
    public boolean moderator(Player player) { return moderators.contains(player.getUniqueId()); }
    /** Whether the player is immobilized by scatter or moderation. */
    public boolean frozen(Player player) {
        // Queried for every movement packet, and both sets are empty for most of a match.
        if (paused.isEmpty() && frozen.isEmpty()) return false;
        UUID id = player.getUniqueId();
        return paused.contains(id) || frozen.contains(id);
    }
    /** Whether lobby PvP practice is enabled for admitted, nonstaff-mode players. */
    public boolean practicing(Player player) { return !stage.locked() && player.getWorld() == lobby && !frozen(player)
                && rules.enabled(PRACTICE) && session.active(player.getUniqueId()); }
    @Override public Optional<World> dimension(World.Environment environment) {
        return Optional.ofNullable(worlds == null ? null : worlds.get(environment));
    }

    /** Changes scenarios, keeping launch-sensitive rules fixed once countdown starts. */
    public boolean toggleScenario(String id) {
        var scenario = scenarios.find(id).orElseThrow(() -> new IllegalArgumentException("Unknown scenario " + id));
        if (scenario.lobbyOnly()) requireLobby();
        if (stage == ENDING) throw new IllegalArgumentException("The match has ended");
        boolean enabled = scenarios.toggle(id);
        checkpointDirty = started();
        return enabled;
    }

    /** The enabled hidden-team scenario, if any. */
    public Optional<Moles> moles() {
        return scenarios.enabled("moles") ? scenarios.find("moles").map(Moles.class::cast) : Optional.empty();
    }

    /** Returns the participant's competition side, including a secret faction when assigned. */
    public String side(Participant participant) {
        if (scenarios.enabled("moles")) {
            String hidden = moles().orElseThrow().side(participant.uuid());
            if (hidden != null) return hidden;
        }
        return WinnerDecider.side(participant);
    }

    /**
     * Tests friendly-fire protection. Once moles are assigned, only a hidden faction protects its members:
     * shielding public teammates would let a team find its mole by checking whose hits land.
     */
    public boolean allies(UUID attacker, UUID victim) {
        Moles hidden = moles().orElse(null);
        if (hidden != null && hidden.assigned()) return hidden.allies(attacker, victim);
        Team team = session.teams().teamOf(attacker).orElse(null);
        return team != null && team == session.teams().teamOf(victim).orElse(null);
    }

    @Override public boolean matchWorld(World world) { return worlds != null && worlds.owns(world); }
    @Override public UUID combatBodyOwner(UUID entity) { return bodies.owner(entity); }
    @Override public java.util.Optional<Inventory> backpack(Team team) { return backpacks.existing(team); }
    @Override public void closeScenarioBackpacks() {
        if (!rules.enabled(BACKPACKS) || session.teams().teamSize() == 1) backpacks.closeViews();
    }
    @Override public ItemStack goldenHead() { return heads.goldenHead(); }
    /** Golden-head recipe and consumption handling. */
    public GoldenHeads heads() { return heads; }

    /** Whether a participant may affect the survival game. */
    @Override public boolean playing(Player player) {
        return started() && player.getGameMode() != GameMode.SPECTATOR && session.active(player.getUniqueId()) && !arrivals.containsKey(player.getUniqueId())
                && matchWorld(player.getWorld());
    }

    /** Adds a currently connected player to the lobby, unfreezes a reconnect, or admits a spectator. */
    public boolean join(Player player) {
        if (whitelistOn && !staff(player) && !whitelisted(player)
                && !session.inContention(player.getUniqueId())) {
            player.kick(text.get(player, "whitelist.denied"));
            return false;
        }
        player.showBossBar(bar);
        if (guests.contains(player.getUniqueId())) {
            moderators.add(player.getUniqueId());
            session.spectators().makeSpectator(player);
            if (started()) player.teleportAsync(worlds.center());
            return true;
        }
        Participant participant = session.join(player);
        if (recovered) text.send(player, "match.resumed", "time", formatTime(elapsedSeconds()));
        if (stage == ENDING || participant.state() != Participant.State.ALIVE) {
            player.getInventory().clear();
            if (started()) player.teleportAsync(worlds.center());
        } else if (!stage.locked()) {
            lobbyPlayer(player);
        } else {
            if (started() && !equipped.contains(player.getUniqueId())) initializeSurvival(player);
            CombatBodies.Recovery recovery = bodies.recover(player.getUniqueId());
            if (recovery != null) {
                Location destination = recovery.location();
                if (stage == UhcStage.DEATHMATCH || !worlds.owns(destination.getWorld()) || (!worlds.netherOpen()
                        && destination.getWorld().getEnvironment() == World.Environment.NETHER)
                        || !destination.getWorld().getWorldBorder().isInside(destination)) {
                    destination = worlds.center();
                }
                beginArrival(player, new Arrival(false, false, recovery.snapshot(), recovery.health(), destination));
            } else if (stage == SCATTER) {
                immobilize(player);
                Location destination = scatter.location(player.getUniqueId());
                if (destination != null) {
                    beginArrival(player, new Arrival(false, false, null, 0, destination));
                }
            } else if (!worlds.owns(player.getWorld())) {
                Location destination = scatter == null ? null : scatter.location(player.getUniqueId());
                beginArrival(player, new Arrival(false, false, null, 0,
                        destination != null && worlds.overworld().getWorldBorder().isInside(destination) ? destination : worlds.center()));
            }
        }
        return true;
    }

    /** Captures the disconnect snapshot before session state and inventory change. */
    public void quit(Player player) {
        parties.leave(player.getUniqueId());
        UUID id = player.getUniqueId();
        Arrival arrival = arrivals.remove(id);
        release(player);
        if (arrival != null && arrival.admit && !arrival.revive) session.teams().leave(id);
        if (started() && session.active(id) && !player.isDead()) {
            Component label = text.get(player, "combat.body", "player", player.getName());
            if (arrival != null && !arrival.admit && arrival.snapshot != null) {
                bodies.disconnect(id, arrival.snapshot, arrival.health, arrival.destination, rules.enabled(BODY), label);
            } else if (matchWorld(player.getWorld())) {
                bodies.disconnect(player, rules.enabled(BODY), label);
            }
        }
        moderators.remove(id);
        player.hideBossBar(bar);
        session.tournamentDeparture(player.getUniqueId());
        session.quit(player, stage.locked());
        if (started()) checkpointDirty = true;
    }

    /** Translation key for a condition blocking match start. */
    public Optional<String> startBlocker() {
        if (stage != LOBBY) return Optional.of("host.stage-blocked");
        if (api.status().drainRequested()) return Optional.of("host.draining");
        if (session.contenders() < rules.number(MIN_PLAYERS)) return Optional.of("host.roster-blocked");
        if (!hasQueuedOpponents()) return Optional.of("host.need-opposing-party");
        if (scenarios.enabled("moles") && rules.teamSize() < 2) return Optional.of("host.moles-teams");
        return Optional.empty();
    }

    private boolean hasQueuedOpponents() {
        return session.tournamentReady() && parties.hasOpponents(session.alive().stream().map(Participant::uuid).toList(), rules.teamSize());
    }

    /** Starts a countdown if enough participants are present and the server is accepting a match. */
    public boolean requestStart() {
        if (startBlocker().isPresent()) return false;
        autoStartPaused = false;
        countdownTicks = 20L * rules.number(Rule.COUNTDOWN);
        switchTo(COUNTDOWN);
        text.broadcast("match.countdown", "time", rules.number(Rule.COUNTDOWN));
        return true;
    }

    /** Cancels a pending launch safely, including draining outstanding chunk requests. */
    public boolean cancelStart() {
        if (preparationCancelled || (stage != COUNTDOWN && stage != PREPARING)) return false;
        autoStartPaused = true;
        if (stage == COUNTDOWN) switchTo(LOBBY);
        else preparationCancelled = true;
        text.broadcast("match.host-cancelled");
        return true;
    }

    /** Validates a host edit and applies immediately to the open lobby. */
    public void edit(Rule rule, String value) {
        requireLobby();
        applyRules(rules.edit(rule, value), rule == SCENARIOS, rule == WHITELIST);
        if (rule == AUTO_START) autoStartPaused = false;
    }

    private void requireLobby() {
        if (stage != LOBBY) throw new IllegalArgumentException("Rules can be edited in the lobby");
    }

    private void applyRules(UhcSettings updated, boolean selectScenarios, boolean applyWhitelist) {
        if (updated.maxPlayers() < session.contenders()) {
            throw new IllegalArgumentException("Maximum players is below the current roster");
        }
        if (selectScenarios) scenarios.select(updated.value(SCENARIOS));
        boolean rerenderLobby = rules.enabled(PRACTICE) != updated.enabled(PRACTICE);
        rules = updated;
        session.configure(updated);
        if (applyWhitelist) whitelistOn(updated.enabled(WHITELIST));
        if (rerenderLobby) session.alive().forEach(p -> p.player().ifPresent(this::lobbyPlayer));
    }

    /** Gets or changes runtime whitelist state. */
    public boolean whitelistOn() { return whitelistOn; }
    /** Enables or disables the runtime whitelist. */
    public void whitelistOn(boolean enabled) {
        whitelistOn = enabled;
        session.advertise(!enabled);
    }
    /** Returns a snapshot of current whitelist entries. */
    public Set<String> whitelist() { return Set.copyOf(whitelist); }

    /** Adds or removes a single normalized whitelist entry. */
    public void allow(String raw, boolean add) {
        String entry = HostPresets.whitelistEntry(raw);
        if (add) {
            whitelist.add(entry);
        } else {
            whitelist.remove(entry);
            Player online = Bukkit.getPlayerExact(entry);
            if (online != null) {
                whitelist.remove(online.getUniqueId().toString());
                whitelist.remove(online.getName().toLowerCase(java.util.Locale.ROOT));
            }
        }
    }

    /** Enrolls everyone already connected, or clears the allowlist. */
    public void allowOnline(boolean add) {
        if (add) Bukkit.getOnlinePlayers().forEach(player -> whitelist.add(player.getUniqueId().toString()));
        else whitelist.clear();
    }

    private boolean whitelisted(Player player) {
        return whitelist.contains(player.getUniqueId().toString())
                || whitelist.contains(player.getName().toLowerCase(java.util.Locale.ROOT));
    }

    /** Toggles manual movement freeze for a connected player. */
    public boolean toggleFreeze(Player player) {
        UUID id = player.getUniqueId();
        boolean now = !frozen.remove(id);
        if (now) frozen.add(id);
        checkpointDirty = started();
        return now;
    }

    /** Enters or exits spectator moderation, preserving the fairness of an active match. */
    public boolean toggleModerator(Player player) {
        UUID id = player.getUniqueId();
        if (moderators.contains(id) && guests.contains(id)) {
            throw new IllegalArgumentException("Guest staff remain in spectator moderation");
        }
        if (moderators.remove(id)) {
            if (!stage.locked()) {
                session.join(player);
                if (session.active(id)) lobbyPlayer(player);
            }
            return false;
        }
        if (stage.locked() && session.inContention(id)) {
            throw new IllegalArgumentException("An active player may not enter moderation mode");
        }
        session.tournamentDeparture(player.getUniqueId());
        session.quit(player, stage.locked());
        moderators.add(id);
        session.spectators().makeSpectator(player);
        return true;
    }

    /** Queues a first entry or host restoration, scoped to the current match world. */
    public boolean lateScatter(Player player, boolean revive, boolean restore, boolean staffOverride) {
        UUID id = player.getUniqueId();
        if (!started() || player.isDead() || moderator(player) || arrivals.containsKey(id)
                || (!staffOverride && elapsedSeconds() >= rules.number(LATE_JOIN))) return false;
        var state = session.participant(id).map(Participant::state).orElse(Participant.State.SPECTATING);
        if (revive ? state != Participant.State.ELIMINATED
                : state != Participant.State.SPECTATING || !session.teams().canAssign()
                || session.contenders() + queuedEntrants() >= rules.maxPlayers()) {
            return false;
        }
        PlayerSnapshot snapshot = restore ? deathSnapshots.get(id) : null;
        Team team = session.teams().assign(id);
        Location nearby = team.members().stream().filter(member -> !member.equals(id) && session.inContention(member))
                .map(this::teamPlacement).filter(at -> at != null && at.getWorld().getWorldBorder().isInside(at))
                .findFirst().orElse(null);
        var arrival = new Arrival(true, revive, snapshot, 0, stage == UhcStage.DEATHMATCH ? worlds.center() : null);
        if (nearby != null && nearby.getWorld() == worlds.overworld()) arrival.preferred = new Point(nearby.getBlockX(), nearby.getBlockZ());
        beginArrival(player, arrival);
        return true;
    }

    private Location teamPlacement(UUID member) {
        Player online = Bukkit.getPlayer(member);
        if (online != null && online.getWorld() == worlds.overworld()) return online.getLocation();
        return scatter == null ? bodies.location(member) : scatter.location(member);
    }

    /** Processes a player's death while Paper still owns the vanilla drop list. */
    public void death(Player player, List<ItemStack> drops, boolean keepInventory) {
        session.participant(player.getUniqueId()).filter(WinnerDecider::active).ifPresent(victim -> {
            PlayerSnapshot snapshot = new PlayerSnapshot(player);
            deathSnapshots.put(victim.uuid(), snapshot);
            finishDeath(victim, snapshot, player.getLocation(), drops, !keepInventory);
        });
    }

    /** Supplies offline gear to the same loot pipeline before spawning the remaining items. */
    public void bodyDeath(UUID owner, Location position) {
        PlayerSnapshot snapshot = bodies.eliminate(owner);
        if (snapshot == null) return;
        session.participant(owner).filter(WinnerDecider::active).ifPresent(victim -> {
            deathSnapshots.put(owner, snapshot);
            List<ItemStack> drops = new ArrayList<>(snapshot.drops());
            var killer = finishDeath(victim, snapshot, position, drops, true);
            dropItems(position, drops);
            if (victim.player().isEmpty()) {
                var cosmetics = api.cosmetics();
                cosmetics.death(owner, position);
                if (killer != null) {
                    killer.player().ifPresent(online -> cosmetics.kill(online, owner, position, true));
                }
            }
        });
    }

    private Participant finishDeath(Participant victim, PlayerSnapshot snapshot, Location position,
                                    List<ItemStack> drops, boolean dropHead) {
        Participant killer = session.creditedKiller(victim.uuid()).orElse(null);
        if (dropHead) heads.drop(victim, snapshot.profile(), position, drops);
        drops.addAll(finalBackpack(victim));
        new UhcDeathLootEvent(this, position, victim, killer, drops).callEvent();
        session.eliminate(victim, killer == null ? EliminationCause.ENVIRONMENT : EliminationCause.KILLED);

        checkpointDirty = true;
        return killer;
    }

    private List<ItemStack> finalBackpack(Participant victim) {
        return victim.team().filter(team -> team.members().stream().noneMatch(
                        member -> !member.equals(victim.uuid()) && session.inContention(member)))
                .map(backpacks::drain).orElse(List.of());
    }

    private static void dropItems(Location position, List<ItemStack> drops) {
        for (ItemStack drop : drops) {
            if (drop != null && !drop.isEmpty()) position.getWorld().dropItemNaturally(position, drop);
        }
    }

    /** Reports measurements gathered by the normal game and scoreboard updates. */
    public void debug(org.bukkit.command.CommandSender sender) {
        text.send(sender, "host.debug-tick", "stage", text.get(sender, "stage." + stage.id()),
                "tps", decimal(Bukkit.getTPS()[0]), "mspt", decimal(Bukkit.getAverageTickTime()),
                "mean", decimal(tickTimings.meanMillis()), "max", decimal(tickTimings.maxMillis()));
        text.send(sender, "host.debug-sections", "arrivals", span(arrivalTimings), "second", span(secondTimings),
                "hud", span(hudTimings), "capture", span(checkpointTimings),
                "write", decimal(checkpoints.lastWriteNanos() / 1_000_000.0));
        text.send(sender, "host.debug-work", "bodies", bodies.bodyCount(),
                "pregen", preparation == null ? 0 : preparation.inFlight(),
                "rate", preparation == null ? 0 : preparation.admissionPerTick(),
                "scatter", scatter == null ? 0 : scatter.inFlight(), "arrivals", arrivals.size(),
                "scenarios", scenarios.enabledCount(), "online", Bukkit.getOnlinePlayers().size(),
                "players", session.contenders());
    }

    /** Starts a fresh measurement window, for example right before meetup. */
    public void resetTimings() {
        for (MatchTimings timings : List.of(tickTimings, arrivalTimings, secondTimings, hudTimings, checkpointTimings)) {
            timings.reset();
        }
    }

    /** Records the time spent updating tab health and team names. */
    public void hudTiming(long nanos) { hudTimings.add(nanos); }

    private static String span(MatchTimings timings) {
        return decimal(timings.meanMillis()) + "/" + decimal(timings.maxMillis());
    }

    private static String decimal(double value) { return String.format(java.util.Locale.ROOT, "%.2f", value); }

    private void tick() {
        long start = System.nanoTime();
        try {
            session.tick();
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.SEVERE, "UHC failed in " + stage.id(), failure);
            if (stage != ENDING) {
                text.broadcast("match.failed");
                abort();
            }
        } finally {
            long spent = System.nanoTime() - start;
            tickTimings.add(spent);
            int limit = rules.number(SLOW_TICK);
            // World registration during preparation is synchronous in Paper and would log on every start.
            if (limit > 0 && stage.locked() && stage != ENDING && spent >= limit * 1_000_000L
                    && start - slowTickLoggedAt >= 10_000_000_000L) {
                slowTickLoggedAt = start;
                plugin.getLogger().warning("Slow UHC tick: " + decimal(spent / 1_000_000.0) + " ms in " + stage.id()
                        + " with " + Bukkit.getOnlinePlayers().size() + " online. Run /uhc debug for a breakdown.");
            }
        }
    }

    private void switchTo(UhcStage next) {
        stage = next;
        session.transition(new Phase() {
            @Override public String id() { return next.id(); }
            @Override public GameState gameState() { return next.state(); }
            @Override public void onTick(long ticks) { step(next, ticks); }
        });
    }

    private void step(UhcStage current, long ticks) {
        if (current.locked() && current != ENDING && !arrivals.isEmpty()) {
            long start = System.nanoTime();
            tickArrivals();
            arrivalTimings.add(System.nanoTime() - start);
        }
        switch (current) {
            case LOBBY -> {
                if (rules.enabled(AUTO_START) && !autoStartPaused && (ticks == 1 || ticks % 20 == 0)) requestStart();
                if (ticks % 20 == 0) display("boss.lobby", 0, "players", session.contenders(), "minimum", rules.number(MIN_PLAYERS));
            }
            case COUNTDOWN -> {
                if (!session.tournamentReady() || session.contenders() < rules.number(MIN_PLAYERS) || api.status().drainRequested()) {
                    switchTo(LOBBY);
                    text.broadcast("match.countdown-cancelled");
                } else if (ticks >= countdownTicks) {
                    if (scenarios.enabled("uhcrun")) {
                        lobbyRules = rules;
                        rules = scenarios.find("uhcrun").map(UhcRun.class::cast).orElseThrow().launchRules(rules);
                        session.configure(rules);
                    }
                    worlds = new MatchWorlds(plugin, lobby, rules, journal);
                    preparation = scenarios.enabled("trialrun")
                            ? new WorldPreparation(worlds, rules,
                                    ((TrialRun) scenarios.find("trialrun").orElseThrow())::prepare)
                            : new WorldPreparation(worlds, rules);
                    switchTo(PREPARING);
                    text.broadcast("world.preparing");
                } else if (ticks % 20 == 0 || ticks == 1) {
                    long seconds = Math.ceilDiv(countdownTicks - ticks, 20);
                    display("boss.countdown", 1.0 * (countdownTicks - ticks) / countdownTicks, "time", seconds);
                    announcer.countdown(seconds);
                }
            }
            case PREPARING -> {
                if (preparationCancelled) {
                    if (preparation.idle() && worlds.unload()) returnToLobby();
                } else if (api.status().drainRequested()) {
                    abort();
                } else if (preparation.tick()) {
                    if (session.contenders() < rules.number(MIN_PLAYERS) || !hasQueuedOpponents()) {
                        if (worlds.unload()) returnToLobby();
                    } else {
                        parties.assign(session.teams(), session.alive().stream().map(Participant::uuid).toList(),
                            rules.teamMode() == UhcSettings.TeamMode.RED_VS_BLUE);
                        session.teams().autoAssign();
                        var participants = List.copyOf(session.alive());
                        scatter = new ScatterBatch(worlds.overworld(), rules, participants);
                        switchTo(SCATTER);
                        participants.forEach(p -> p.player().ifPresent(this::immobilize));
                        text.broadcast("scatter.start");
                    }
                } else if (ticks % 20 == 0 || ticks == 1) {
                    display("boss.preparing", preparation.progress(), "percent", Math.round(preparation.progress() * 100));
                }
            }
            case SCATTER -> {
                if (scatter.tick()) {
                    session.alive().forEach(p -> p.player().ifPresent(player -> {
                        initializeSurvival(player);
                        if (!arrivals.containsKey(player.getUniqueId())) release(player);
                    }));
                    clock = new MatchClock(rules);
                    switchTo(GRACE);
                    if (stage == ENDING) return;
                    session.alive().forEach(p -> p.player().filter(this::playing).ifPresent(this::playerReady));
                    text.broadcast("match.grace", "time", rules.number(PVP));
                    announcer.started(rules.number(PVP));
                    advanceClock();
                    checkpoint();
                } else if (ticks % 10 == 0 || ticks == 1) {
                    display("boss.scatter", scatter.progress(), "percent", Math.round(scatter.progress() * 100));
                }
            }
            case GRACE, PVP, MEETUP, DEATHMATCH -> {
                matchTicks++;
                if (matchTicks % 20 == 0) {
                    long second = System.nanoTime();
                    advanceClock();
                    if (stage == ENDING) return;
                    announcer.warn(clock.upcoming(), clock.elapsed());
                    for (UUID uuid : session.expiredDisconnects()) {
                        session.participant(uuid).ifPresent(participant -> {
                            Location at = bodies.location(uuid);
                            if (at == null || !worlds.owns(at.getWorld()) || !at.getWorld().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) {
                                at = worlds.center();
                            }
                            PlayerSnapshot saved = bodies.eliminate(uuid);
                            if (saved != null) {
                                deathSnapshots.put(uuid, saved);
                                dropItems(at, saved.drops());
                            }
                            dropItems(at, finalBackpack(participant));
                            session.eliminate(participant, EliminationCause.DISQUALIFIED);
                            checkpointDirty = true;
                        });
                    }
                    nextMilestone().ifPresent(next -> {
                        long remaining = clock.remaining(next.second());
                        display("boss.playing", (double) remaining / Math.max(1, next.second()),
                                "phase", text.get(Bukkit.getConsoleSender(), "stage." + stage.id()),
                                "milestone", text.get(Bukkit.getConsoleSender(), milestoneKey(next)),
                                "time", formatTime(remaining));
                    });
                    decideWinner(false).ifPresent(winners -> finish(winners));
                    secondTimings.add(System.nanoTime() - second);
                    // Capturing 100 inventories costs milliseconds, so a burst of deaths shares one checkpoint.
                    if (matchTicks % (20L * rules.number(CHECKPOINT)) == 0
                            || (checkpointDirty && matchTicks - checkpointedAt >= DIRTY_CHECKPOINT_TICKS)) checkpoint();
                }
            }
            case ENDING -> {
                if (ticks >= 20L * rules.number(END_DELAY) && !cleaned
                        && (preparation == null || preparation.idle()) && (scatter == null || scatter.idle())
                        && arrivals.values().stream().allMatch(Arrival::idle)) {
                    checkpoints.retire();
                    if (checkpoints.retired() && (worlds == null || worlds.unload())) {
                        cleaned = true;
                        session.recycle(Duration.ZERO);
                        Bukkit.getOnlinePlayers().forEach(player -> player.hideBossBar(bar));
                    }
                }
            }
        }
    }

    private void returnToLobby() {
        worlds = null;
        preparation = null;
        preparationCancelled = false;
        if (lobbyRules != null) {
            rules = lobbyRules;
            lobbyRules = null;
            session.configure(rules);
        }
        switchTo(LOBBY);
    }

    /** Applies a staff heal to online and offline entrants alike. */
    public void heal() {
        if (!started()) throw new IllegalArgumentException("The match must be in progress");
        session.alive().forEach(participant -> {
            bodies.heal(participant.uuid());
            Arrival arrival = arrivals.get(participant.uuid());
            if (arrival != null && arrival.snapshot != null && !arrival.admit) {
                arrival.health = arrival.snapshot.maxHealth();
            }
            participant.player().filter(player -> !player.isDead())
                    .ifPresent(player -> player.setHealth(PlayerSnapshot.maxHealth(player)));
        });
        text.broadcast("match.final-heal");
    }

    /** Overrides the current PvP state. The scheduled PvP milestone still runs. */
    public void setPvp(boolean enabled) {
        if (!started()) throw new IllegalArgumentException("The match must be in progress");
        if (pvp == enabled) return;
        pvp = enabled;
        checkpointDirty = true;
        if (enabled && stage == GRACE) switchTo(UhcStage.PVP);
        if (started()) text.broadcast(enabled ? "match.pvp" : "match.pvp-disabled");
    }

    private void advanceClock() {
        for (var milestone : clock.advance(matchTicks)) {
            if (stage == ENDING) return;
            switch (milestone.type()) {
                case FINAL_HEAL -> heal();
                case PVP -> setPvp(true);
                case BORDER -> {
                    var border = milestone.border();
                    worlds.shrink(border.diameter(), border.durationSeconds());
                    text.broadcast("world.border", "size", border.diameter(), "time", border.durationSeconds());
                }
                case NETHER_CLOSE -> {
                    worlds.closeNether();
                    var nether = worlds.get(World.Environment.NETHER);
                    if (nether != null) {
                        nether.getPlayers().forEach(player ->
                                beginArrival(player, new Arrival(false, false, null, 0, worlds.center())));
                    }
                    text.broadcast("world.nether-closed");
                }
                case MEETUP -> {
                    switchTo(UhcStage.MEETUP);
                    if (stage == ENDING) return;
                    Component coords = Component.text("0, 0");
                    text.broadcast("match.meetup", "coords", coords);
                }
                case DEATHMATCH -> {
                    switchTo(UhcStage.DEATHMATCH);
                    if (stage == ENDING) return;
                    worlds.closeNether();
                    int count = session.alive().size();
                    double radius = Math.min(rules.number(CENTER_RADIUS), rules.number(BORDER_FINAL) / 2.0 - 2);
                    int i = 0;
                    for (Participant participant : session.alive()) {
                        double angle = 2 * Math.PI * i++ / count;
                        Location target = worlds.center().add(Math.cos(angle) * radius, 0, Math.sin(angle) * radius);
                        participant.player().ifPresent(player ->
                                beginArrival(player, new Arrival(false, false, null, 0, target)));
                    }
                    text.broadcast("match.deathmatch");
                }
                case TIME_LIMIT -> finish(decideWinner(true).orElse(List.of()));
            }
            if (stage != ENDING) announcer.reached(milestone);
        }
    }

    private Optional<List<Participant>> decideWinner(boolean timeExpired) {
        return WinnerDecider.decide(session.participants(), timeExpired, this::side);
    }

    private void abort() {
        announceResult = false;
        session.abort();
    }

    private void finish(Collection<Participant> winners) {
        announceResult = true;
        if (started() && scenarios.enabledCount() > 0) {
            winners.forEach(winner -> session.stat(winner.uuid(), "scenario_wins", 1));
        }
        session.end(winners);
    }

    private void endNormally(Collection<Participant> winners) {
        enterEnding();
        if (!announceResult) return;
        if (winners.isEmpty()) text.broadcast("match.draw");
        else text.broadcast("match.winner", "players", String.join(", ", winners.stream().map(Participant::name).toList()));
        announcer.result(winners.stream().map(Participant::name).toList());
    }

    private void enterEnding() {
        checkpoints.retire();
        scenarios.close();
        bodies.close();
        backpacks.close();
        Bukkit.getOnlinePlayers().forEach(player -> {
            release(player);
            session.spectators().makeSpectator(player);
        });
        frozen.clear();
        switchTo(ENDING);
        display("boss.ending", 1);
    }

    private void display(String key, double progress, Object... placeholders) {
        bar.name(text.get(Bukkit.getConsoleSender(), key, placeholders));
        bar.progress((float) Math.clamp(progress, 0, 1));
    }

    private void lobbyPlayer(Player player) {
        reset(player, rules.enabled(PRACTICE) ? GameMode.SURVIVAL : GameMode.ADVENTURE);
        player.teleportAsync(lobbySpawn());
        if (rules.enabled(PRACTICE)) {
            player.getInventory().addItem(org.bukkit.inventory.ItemStack.of(org.bukkit.Material.IRON_SWORD),
                    org.bukkit.inventory.ItemStack.of(org.bukkit.Material.COOKED_BEEF, 8));
        }
    }

    private void initializeSurvival(Player player) {
        reset(player, GameMode.SURVIVAL);
        player.setRespawnLocation(worlds.center(), true);
        equipped.add(player.getUniqueId());
    }

    private void reset(Player player, GameMode mode) {
        player.setGameMode(mode);
        player.getInventory().clear();
        player.setExperienceLevelAndProgress(0);
        player.clearActivePotionEffects();
        player.setHealth(PlayerSnapshot.maxHealth(player));
        player.setFoodLevel(20);
        player.setSaturation(5);
        player.setFireTicks(0);
        player.setFallDistance(0);
    }

    private void immobilize(Player player) {
        paused.add(player.getUniqueId());
        player.closeInventory();
        player.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS, PotionEffect.INFINITE_DURATION, 0, false, false, false));
    }

    private void release(Player player) {
        if (paused.remove(player.getUniqueId())) player.removePotionEffect(PotionEffectType.BLINDNESS);
    }

    private int queuedEntrants() { return (int) arrivals.values().stream().filter(arrival -> arrival.admit && !arrival.revive).count(); }

    private void beginArrival(Player player, Arrival arrival) {
        Arrival existing = arrivals.get(player.getUniqueId());
        if (existing != null && !existing.idle()) return;
        arrivals.put(player.getUniqueId(), arrival);
        immobilize(player);
    }

    private void tickArrivals() {
        if (arrivals.isEmpty()) return;
        int budget = ScatterBatch.budget(rules.number(SCATTER_RATE), Bukkit.getAverageTickTime(), rules.number(PREGEN_MSPT));
        int inFlight = (int) arrivals.values().stream().filter(arrival -> !arrival.idle()).count();
        for (var iterator = arrivals.entrySet().iterator(); iterator.hasNext();) {
            var entry = iterator.next();
            Player player = Bukkit.getPlayer(entry.getKey());
            Arrival arrival = entry.getValue();
            if (player == null || !player.isOnline()) {
                iterator.remove();
                if (arrival.admit && !arrival.revive) session.teams().leave(entry.getKey());
                continue;
            }
            if (arrival.teleport != null) {
                if (!arrival.teleport.isDone()) continue;
                iterator.remove();
                boolean teleported = arrival.teleport.handle((success, error) -> error == null && success).join();
                if (teleported && (!arrival.admit || session.admit(player, arrival.revive))) {
                    if (stage != SCATTER) release(player);
                    if (arrival.admit) {
                        initializeSurvival(player);
                        if (arrival.snapshot != null) arrival.snapshot.restoreInventory(player);
                    } else if (arrival.snapshot != null) {
                        arrival.snapshot.restore(player, arrival.health);
                    }
                    if (arrival.admit) checkpointDirty = true;
                    if (playing(player)) {
                        playerReady(player);
                        if (!arrival.admit && arrival.snapshot != null) {
                            player.setHealth(Math.clamp(arrival.health, 1, PlayerSnapshot.maxHealth(player)));
                        }
                    }
                    text.send(player, "scatter.complete");
                } else {
                    if (arrival.admit && !arrival.revive) session.teams().leave(player.getUniqueId());
                    release(player);
                    text.send(player, "scatter.unavailable");
                    if (!arrival.admit && !worlds.owns(player.getWorld())) {
                        session.participant(player.getUniqueId()).ifPresent(p -> {
                            if (arrival.snapshot != null) {
                                deathSnapshots.put(p.uuid(), arrival.snapshot);
                                dropItems(worlds.center(), arrival.snapshot.drops());
                            }
                            dropItems(worlds.center(), finalBackpack(p));
                            session.eliminate(p, EliminationCause.DISQUALIFIED);
                        });
                    }
                }
                continue;
            }
            if (budget <= 0 || inFlight >= 4 * rules.number(SCATTER_RATE)) continue;
            if (!arrival.idle()) continue;
            budget--;
            if (arrival.destination == null) {
                if (arrival.search == null) {
                    Set<UUID> teammates = session.teams().teamOf(player.getUniqueId()).map(Team::members).orElse(Set.of());
                    List<Point> others = session.alive().stream().filter(p -> !teammates.contains(p.uuid()))
                            .flatMap(p -> p.player().stream()).filter(p -> p.getWorld() == worlds.overworld())
                            .map(p -> new Point(p.getLocation().getBlockX(), p.getLocation().getBlockZ())).toList();
                    int distance = Math.min(rules.number(SCATTER_DISTANCE), Math.max(1,
                            (int) worlds.overworld().getWorldBorder().getSize() / 12));
                    arrival.search = new ScatterSearch(worlds.overworld(), 1, distance, rules.number(SCATTER_ATTEMPTS), others, arrival.preferred);
                }
                List<Location> result = arrival.search.tick();
                if (result == null) {
                    if (!arrival.search.idle()) inFlight++;
                    continue;
                }
                if (result.isEmpty()) {
                    iterator.remove();
                    if (arrival.admit && !arrival.revive) session.teams().leave(player.getUniqueId());
                    release(player);
                    text.send(player, "scatter.unavailable");
                    continue;
                }
                arrival.destination = result.getFirst();
            }
            Location target = arrival.destination;
            if (!target.getWorld().getWorldBorder().isInside(target)) target = worlds.center();
            arrival.teleport = player.teleportAsync(target, TeleportCause.PLUGIN);
            inFlight++;
        }
    }

    private void playerReady(Player player) {
        new UhcPlayerReadyEvent(this, player).callEvent();
    }

    /** Translation key used for the next scheduled event. */
    public static String milestoneKey(MatchClock.Milestone milestone) {
        return "milestone." + milestone.type().name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
    }

    /** Formats elapsed time for the sidebar and boss bar. */
    public static String formatTime(long seconds) {
        return "%d:%02d".formatted(seconds / 60, seconds % 60);
    }

    /** Restores a player after vanilla respawn. */
    public void respawned(Player player) {
        if (!player.isOnline()) return;
        if (!stage.locked() && session.active(player.getUniqueId())) lobbyPlayer(player);
        else session.spectators().makeSpectator(player);
    }

    @Override
    public void close() {
        if (assignments != null) assignments.close();
        session.logPendingResult();
        try {
            checkpoint();
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.WARNING, "Could not capture final UHC checkpoint", failure);
        } finally {
            checkpoints.close();
        }
        scenarios.close();
        heads.close();
        bodies.close();
        backpacks.close();
        for (Player player : Bukkit.getOnlinePlayers()) {
            release(player);
            player.hideBossBar(bar);
            // Paper releases plugin-scoped visibility on disable. Resyncing would hide players again.
            if (plugin.isEnabled()) session.spectators().remove(player);
        }
        if (worlds != null && !cleaned && !started() && (!recovered || checkpoints.retired())) worlds.shutdown();
    }

    private static final class Arrival {
        private final boolean admit;
        private final boolean revive;
        private final PlayerSnapshot snapshot;
        private double health;
        private Location destination;
        private ScatterSearch search;
        private Point preferred;
        private CompletableFuture<Boolean> teleport;

        private Arrival(boolean admit, boolean revive, PlayerSnapshot snapshot, double health, Location destination) {
            this.admit = admit;
            this.revive = revive;
            this.snapshot = snapshot;
            this.health = health;
            this.destination = destination;
        }

        private boolean idle() { return (search == null || search.idle()) && (teleport == null || teleport.isDone()); }
    }
}
