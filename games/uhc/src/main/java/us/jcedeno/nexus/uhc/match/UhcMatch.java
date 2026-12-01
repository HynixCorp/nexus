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
import us.jcedeno.nexus.uhc.config.UhcSettings;
import us.jcedeno.nexus.uhc.scenario.ScenarioContext;
import us.jcedeno.nexus.uhc.scenario.ScenarioManager;
import us.jcedeno.nexus.uhc.team.Backpacks;
import us.jcedeno.nexus.uhc.ui.UhcText;
import us.jcedeno.nexus.uhc.world.MatchWorlds;
import us.jcedeno.nexus.uhc.world.ScatterBatch;
import us.jcedeno.nexus.uhc.world.ScatterGeometry.Point;
import us.jcedeno.nexus.uhc.world.ScatterSearch;
import us.jcedeno.nexus.uhc.world.WorldPreparation;

/** Owns UHC gameplay from lobby admission through world cleanup. */
public final class UhcMatch implements ScenarioContext, AutoCloseable {
    private static final GameDefinition DEFINITION = new GameDefinition("uhc", "<red>Ultra Hardcore", 2, 300,
            List.of("solo", "duos", "teams-3", "teams-4", "teams-5", "teams-6", "teams-7", "teams-8",
                    "teams-9", "teams-10", "red-vs-blue"));
    private final Plugin plugin;
    private final NexusApi api;
    private final World lobby;
    private final UhcText text;
    private final UhcSession session;
    private final ScenarioManager scenarios;
    private final CombatBodies bodies;
    private final Backpacks backpacks = new Backpacks();
    private final Set<UUID> paused = new HashSet<>();
    private final Set<UUID> frozen = new HashSet<>();
    private final Set<UUID> equipped = new HashSet<>();
    private final Set<UUID> moderators = new HashSet<>();
    private final Set<String> whitelist = new HashSet<>();
    private final Map<UUID, PlayerSnapshot> deathSnapshots = new HashMap<>();
    private final Map<UUID, Arrival> arrivals = new HashMap<>();
    private final BossBar bar = BossBar.bossBar(Component.empty(), 0, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);
    private final boolean official;
    private final String owner;
    private UhcSettings rules;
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

    /** Reads platform ownership and activates the configured UHC scenarios. */
    public UhcMatch(Plugin plugin, NexusApi api, UhcSettings settings) {
        this.plugin = plugin;
        this.api = api;
        rules = settings;
        text = new UhcText(api.messages());
        lobby = Bukkit.getWorlds().getFirst();
        lobby.setGameRule(org.bukkit.GameRules.SPAWN_MOBS, false);
        lobby.setGameRule(org.bukkit.GameRules.LOCATOR_BAR, false);
        official = api.context().kind() == ServerKind.SERVER_KIND_MINIGAME && !api.standalone();
        owner = api.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME
                ? api.context().ownerUuid().orElse("") : "";
        whitelistOn = rules.enabled(WHITELIST);
        session = new UhcSession(plugin, api, rules, DEFINITION, this::endNormally);
        bodies = new CombatBodies();
        scenarios = new ScenarioManager(this);
        try {
            scenarios.select(rules.value(SCENARIOS));
        } catch (IllegalArgumentException failure) {
            plugin.getLogger().warning("Could not apply uhc.scenarios: " + failure.getMessage());
        }
    }

    /** Publishes the lobby phase and starts the match clock. */
    public void start() {
        switchTo(LOBBY);
        session.configure(rules);
        session.advertise(!whitelistOn);
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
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
    /** Current UHC phase. */
    public UhcStage stage() { return stage; }
    /** Core services shared by the UI. */
    public NexusApi api() { return api; }
    /** UHC translation access. */
    public UhcText text() { return text; }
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
    public boolean staff(Player player) { return host(player) || player.hasPermission("nexus.uhc.moderate"); }
    /** Whether a player has opted into spectator moderation. */
    public boolean moderator(Player player) { return moderators.contains(player.getUniqueId()); }
    /** Whether the player is immobilized by scatter or moderation. */
    public boolean frozen(Player player) { return paused.contains(player.getUniqueId()) || frozen.contains(player.getUniqueId()); }
    /** Whether lobby PvP practice is enabled for admitted, nonstaff-mode players. */
    public boolean practicing(Player player) { return !stage.locked() && rules.enabled(PRACTICE) && session.active(player.getUniqueId()); }
    /** Whether a participant may affect the survival game. */
    public boolean playing(Player player) {
        return started() && session.active(player.getUniqueId()) && !arrivals.containsKey(player.getUniqueId())
                && worlds != null && worlds.owns(player.getWorld());
    }

    /** Adds a currently connected player to the lobby, unfreezes a reconnect, or admits a spectator. */
    public boolean join(Player player) {
        if (whitelistOn && !host(player) && !whitelisted(player)
                && !session.inContention(player.getUniqueId())) {
            player.kick(text.get(player, "whitelist.denied"));
            return false;
        }
        player.showBossBar(bar);
        Participant participant = session.join(player);
        if (stage == ENDING || participant.state() != Participant.State.ALIVE) {
            player.getInventory().clear();
            if (started()) player.teleportAsync(worlds.center());
        } else if (!stage.locked()) {
            lobbyPlayer(player);
        } else {
            if (started() && !equipped.contains(player.getUniqueId())) initializeSurvival(player);
            CombatBodies.Recovery recovery = bodies.recover(player.getUniqueId());
            if (recovery != null) {
                Location destination = recovery.snapshot().location();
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
                Location destination = scatter.location(player.getUniqueId());
                beginArrival(player, new Arrival(false, false, null, 0,
                        destination != null && worlds.overworld().getWorldBorder().isInside(destination) ? destination : worlds.center()));
            }
        }
        return true;
    }

    /** Captures the disconnect snapshot before session state and inventory change. */
    public void quit(Player player) {
        UUID id = player.getUniqueId();
        Arrival arrival = arrivals.remove(id);
        release(player);
        if (arrival != null && arrival.admit && !arrival.revive) session.teams().leave(id);
        if (arrival != null && !arrival.admit && arrival.snapshot != null) {
            arrival.snapshot.restore(player, arrival.health);
        }
        if (started() && session.active(id) && worlds.owns(player.getWorld()) && !player.isDead()) {
            bodies.disconnect(player, rules.enabled(BODY), text.get(player, "combat.body", "player", player.getName()));
        }
        moderators.remove(id);
        player.hideBossBar(bar);
        session.quit(player, stage.locked());
    }

    /** Starts a countdown if enough participants are present and the server is accepting a match. */
    public boolean requestStart() {
        if (stage != LOBBY || session.alive().size() < rules.number(MIN_PLAYERS) || api.status().drainRequested()) {
            return false;
        }
        countdownTicks = 20L * rules.number(Rule.COUNTDOWN);
        switchTo(COUNTDOWN);
        text.broadcast("match.countdown", "time", rules.number(Rule.COUNTDOWN));
        return true;
    }

    /** Validates a host edit and applies immediately to the open lobby. */
    public void edit(Rule rule, String value) {
        if (stage != LOBBY) throw new IllegalArgumentException("Rules can be edited in the lobby");
        UhcSettings updated = rules.edit(rule, value);
        if (updated.maxPlayers() < session.alive().size()) {
            throw new IllegalArgumentException("Maximum players is below the current roster");
        }
        if (rule == SCENARIOS) scenarios.select(updated.value(SCENARIOS));
        boolean rerenderLobby = rule == PRACTICE;
        if (rule == WHITELIST) whitelistOn(updated.enabled(WHITELIST));
        rules = updated;
        session.configure(updated);
        if (rerenderLobby) session.alive().forEach(p -> p.player().ifPresent(this::lobbyPlayer));
    }

    /** Gets or changes runtime whitelist state. */
    public boolean whitelistOn() { return whitelistOn; }
    /** Enables or disables the runtime whitelist. */
    public void whitelistOn(boolean enabled) {
        whitelistOn = enabled;
        session.advertise(!enabled);
    }
    /** Returns the mutable allowlist, accessed from the server thread by commands. */
    public Set<String> whitelist() { return whitelist; }

    private boolean whitelisted(Player player) {
        return whitelist.contains(player.getUniqueId().toString())
                || whitelist.contains(player.getName().toLowerCase(java.util.Locale.ROOT));
    }

    /** Toggles manual movement freeze for a connected player. */
    public boolean toggleFreeze(Player player) {
        UUID id = player.getUniqueId();
        if (frozen.remove(id)) return false;
        frozen.add(id);
        return true;
    }

    /** Enters or exits spectator moderation, preserving the fairness of an active match. */
    public boolean toggleModerator(Player player) {
        UUID id = player.getUniqueId();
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
                || session.alive().size() + queuedEntrants() >= rules.maxPlayers()) {
            return false;
        }
        PlayerSnapshot snapshot = restore ? deathSnapshots.get(id) : null;
        Team team = session.teams().assign(id);
        Location nearby = team.members().stream().filter(member -> !member.equals(id) && session.inContention(member))
                .map(this::teamPlacement).filter(at -> at != null && at.getWorld().getWorldBorder().isInside(at))
                .findFirst().orElse(null);
        var arrival = new Arrival(true, revive, snapshot, 0, stage == UhcStage.DEATHMATCH ? worlds.center() : null);
        if (nearby != null) arrival.preferred = new Point(nearby.getBlockX(), nearby.getBlockZ());
        beginArrival(player, arrival);
        return true;
    }

    private Location teamPlacement(UUID member) {
        Player online = Bukkit.getPlayer(member);
        if (online != null && online.getWorld() == worlds.overworld()) return online.getLocation();
        return scatter.location(member);
    }

    /** Handles death bookkeeping, including deferring winner selection for simultaneous deaths. */
    public void death(Player player, EliminationCause cause) {
        UUID id = player.getUniqueId();
        session.participant(id).filter(WinnerDecider::active).ifPresent(participant -> {
            deathSnapshots.put(id, new PlayerSnapshot(player));
            eliminate(participant, cause, player.getLocation());
        });
    }

    /** Resolves a slain combat body to its owning participant. */
    public void bodyDeath(UUID owner, Location position) {
        PlayerSnapshot snapshot = bodies.eliminate(owner, position);
        if (snapshot != null) deathSnapshots.put(owner, snapshot);
        session.participant(owner).ifPresent(p -> eliminate(p, EliminationCause.KILLED, position));
    }

    private void eliminate(Participant player, EliminationCause cause, Location position) {
        if (!session.inContention(player.uuid())) return;
        session.eliminate(player, cause);
        if (position != null) {
            player.team().filter(team -> !team.alive()).ifPresent(team -> backpacks.drop(team, position));
        }
    }

    private void tick() {
        try {
            session.tick();
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.SEVERE, "UHC failed in " + stage.id(), failure);
            if (stage != ENDING) {
                text.broadcast("match.failed");
                finish(List.of(), false);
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
        if (current.locked() && current != ENDING) tickArrivals();
        switch (current) {
            case LOBBY -> {
                if (official) requestStart();
                if (ticks % 20 == 0) display("boss.lobby", 0, "players", session.alive().size(), "minimum", rules.number(MIN_PLAYERS));
            }
            case COUNTDOWN -> {
                if (session.alive().size() < rules.number(MIN_PLAYERS) || api.status().drainRequested()) {
                    switchTo(LOBBY);
                    text.broadcast("match.countdown-cancelled");
                } else if (ticks >= countdownTicks) {
                    worlds = new MatchWorlds(plugin, lobby, rules);
                    preparation = new WorldPreparation(worlds, rules);
                    switchTo(PREPARING);
                    text.broadcast("world.preparing");
                } else if (ticks % 20 == 0 || ticks == 1) {
                    display("boss.countdown", 1.0 * (countdownTicks - ticks) / countdownTicks,
                            "time", Math.ceilDiv(countdownTicks - ticks, 20));
                }
            }
            case PREPARING -> {
                if (api.status().drainRequested()) {
                    finish(List.of(), false);
                } else if (preparation.tick()) {
                    if (session.alive().size() < rules.number(MIN_PLAYERS)) {
                        if (worlds.unload()) {
                            worlds = null;
                            preparation = null;
                            switchTo(LOBBY);
                        }
                    } else {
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
                    text.broadcast("match.grace", "time", rules.number(PVP));
                    advanceClock();
                } else if (ticks % 10 == 0 || ticks == 1) {
                    display("boss.scatter", scatter.progress(), "percent", Math.round(scatter.progress() * 100));
                }
            }
            case GRACE, PVP, MEETUP, DEATHMATCH -> {
                matchTicks++;
                advanceClock();
                if (stage == ENDING) return;
                if (matchTicks % 20 == 0) {
                    for (UUID uuid : session.expiredDisconnects()) {
                        session.participant(uuid).ifPresent(participant -> {
                            Location at = bodies.location(uuid);
                            if (at == null || !worlds.owns(at.getWorld()) || !at.getWorld().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) {
                                at = worlds.center();
                            }
                            PlayerSnapshot saved = bodies.eliminate(uuid, at);
                            if (saved != null) deathSnapshots.put(uuid, saved);
                            eliminate(participant, EliminationCause.DISQUALIFIED, at);
                        });
                    }
                    nextMilestone().ifPresent(next -> {
                        long remaining = clock.remaining(next.second());
                        display("boss.playing", (double) remaining / Math.max(1, next.second()),
                                "phase", text.get(Bukkit.getConsoleSender(), "stage." + stage.id()),
                                "milestone", text.get(Bukkit.getConsoleSender(), milestoneKey(next)),
                                "time", formatTime(remaining));
                    });
                }
                if (matchTicks >= 20) {
                    WinnerDecider.decide(session.participants(), false).ifPresent(winners -> finish(winners, true));
                }
            }
            case ENDING -> {
                if (ticks >= 20L * rules.number(END_DELAY) && !cleaned
                        && (preparation == null || preparation.idle()) && (scatter == null || scatter.idle())
                        && arrivals.values().stream().allMatch(Arrival::idle)) {
                    if (worlds == null || worlds.unload()) {
                        cleaned = true;
                        session.recycle(Duration.ZERO);
                        Bukkit.getOnlinePlayers().forEach(player -> player.hideBossBar(bar));
                    }
                }
            }
        }
    }

    private void advanceClock() {
        for (var milestone : clock.advance(matchTicks)) {
            switch (milestone.type()) {
                case FINAL_HEAL -> {
                    session.alive().forEach(participant -> {
                        bodies.heal(participant.uuid());
                        participant.player().filter(player -> !player.isDead())
                                .ifPresent(player -> player.setHealth(PlayerSnapshot.maxHealth(player)));
                    });
                    text.broadcast("match.final-heal");
                }
                case PVP -> {
                    pvp = true;
                    switchTo(UhcStage.PVP);
                    text.broadcast("match.pvp");
                }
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
                    Component coords = Component.text("0, 0");
                    text.broadcast("match.meetup", "coords", coords);
                }
                case DEATHMATCH -> {
                    switchTo(UhcStage.DEATHMATCH);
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
                case TIME_LIMIT -> finish(WinnerDecider.decide(session.participants(), true).orElse(List.of()), true);
            }
        }
    }

    private void finish(Collection<Participant> winners, boolean announce) {
        if (!announce) enterEnding();
        session.end(winners);
    }

    private void endNormally(Collection<Participant> winners) {
        enterEnding();
        if (winners.isEmpty()) text.broadcast("match.draw");
        else text.broadcast("match.winner", "players", String.join(", ", winners.stream().map(Participant::name).toList()));
    }

    private void enterEnding() {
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
        int budget = rules.number(SCATTER_RATE);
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
                    text.send(player, "scatter.complete");
                } else {
                    if (arrival.admit && !arrival.revive) session.teams().leave(player.getUniqueId());
                    release(player);
                    text.send(player, "scatter.unavailable");
                    if (!arrival.admit && !worlds.owns(player.getWorld())) {
                        session.participant(player.getUniqueId()).ifPresent(p -> eliminate(p, EliminationCause.DISQUALIFIED, null));
                    }
                }
                continue;
            }
            if (budget <= 0) continue;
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
                if (result == null) continue;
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
        }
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
        scenarios.close();
        bodies.close();
        backpacks.close();
        for (Player player : Bukkit.getOnlinePlayers()) {
            release(player);
            player.hideBossBar(bar);
            session.spectators().remove(player);
        }
        if (worlds != null && !cleaned) worlds.shutdown();
    }

    private static final class Arrival {
        private final boolean admit;
        private final boolean revive;
        private final PlayerSnapshot snapshot;
        private final double health;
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
