package us.jcedeno.nexus.meetup;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed;
import static us.jcedeno.nexus.game.participant.Participant.State.ALIVE;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.stream.Collectors;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.EndingPhase;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.team.Team;
import us.jcedeno.nexus.game.vote.Ballot;
import us.jcedeno.nexus.game.world.BorderSchedule.Shrink;
import us.jcedeno.nexus.game.world.BorderSchedule;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Match-local state, mutated exclusively on the Paper server thread. */
final class MeetupMatch {
    private enum Stage {
        WAITING(GameState.GAME_STATE_WAITING), COUNTDOWN(GameState.GAME_STATE_STARTING),
        SCATTER(GameState.GAME_STATE_IN_GAME), FIGHT(GameState.GAME_STATE_IN_GAME);

        final GameState state;

        Stage(GameState state) { this.state = state; }
    }

    final JavaPlugin plugin;
    final GameSession session;
    final NexusApi core;
    final MeetupSettings settings;
    final MeetupArena arena;
    final MeetupKits kits;
    final Ballot<Scenario> ballot;
    private final Random random = new Random();
    private final QueuedParties parties = new QueuedParties();
    private final Map<UUID, Long> seeds = new HashMap<>();
    private final Set<UUID> rerolled = new HashSet<>();
    private final Map<UUID, Integer> sides = new HashMap<>();
    private final Set<UUID> arrived = new HashSet<>();
    private final Map<UUID, Long> cleanUntil = new HashMap<>();
    private final UUID owner;
    private final boolean autoStart;
    private List<Participant> roster = List.of();
    private Map<UUID, Location> spawns = Map.of();
    private Scenario scenario;
    private Scenario forcedScenario;
    private int radius;
    private int countdown;
    private boolean rerolls;
    private long freezeAt = -1;
    private long fightTicks;
    private Shrink border;
    private BorderSchedule shrink;
    private boolean forced;

    MeetupMatch(JavaPlugin plugin, GameSession session, NexusApi core, MeetupSettings settings,
                MeetupArena arena, MeetupKits kits) {
        this.plugin = plugin;
        this.session = session;
        this.core = core;
        this.settings = settings;
        this.arena = arena;
        this.kits = kits;
        boolean custom = core.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
        owner = custom ? core.context().ownerUuid().map(UUID::fromString).orElse(null) : null;
        autoStart = !custom && (core.standalone() || core.context().kind() == ServerKind.SERVER_KIND_MINIGAME);
        radius = settings.border().startRadius();
        countdown = settings.countdown();
        rerolls = settings.reroll();
        ballot = new Ballot<>(settings.pool(), settings.ballotSize(), random);
    }

    Phase initial() { return new RoundPhase(Stage.WAITING); }
    Scenario scenario() { return scenario; }
    Scenario forcedScenario() { return forcedScenario; }
    boolean voting() { return settings.voting() && forcedScenario == null; }
    boolean canConfigure(Player player) {
        return core.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME && in(Stage.WAITING)
            && (player.getUniqueId().equals(owner) || player.hasPermission("nexus.meetup.host"));
    }
    boolean frozen() { return in(Stage.SCATTER); }
    boolean inLobby() { return in(Stage.WAITING) || in(Stage.COUNTDOWN); }
    boolean rerolls() { return rerolls; }
    boolean rerolled(Player player) { return rerolled.contains(player.getUniqueId()); }
    int radius() { return radius; }
    int countdown() { return countdown; }

    boolean entrant(Player player) {
        return session.participant(player.getUniqueId()).filter(p -> p.state() == ALIVE).isPresent();
    }

    boolean fighting(Player player) {
        return in(Stage.FIGHT) && participantInArena(player) && arrived.contains(player.getUniqueId());
    }

    boolean participantInArena(Player player) {
        return player.getWorld().equals(arena.world()) && sides.containsKey(player.getUniqueId()) && entrant(player);
    }

    boolean allied(Player first, Player second) {
        Integer side = sides.get(first.getUniqueId());
        return side != null && side.equals(sides.get(second.getUniqueId()));
    }

    boolean protectedByNoClean(Player player) {
        return cleanUntil.getOrDefault(player.getUniqueId(), 0L) > fightTicks;
    }

    void forfeitProtection(Player player) { cleanUntil.remove(player.getUniqueId()); }

    void eliminated(Participant victim, Participant killer) {
        cleanUntil.remove(victim.uuid());
        if (scenario == Scenario.NO_CLEAN && in(Stage.FIGHT) && killer != null && killer.state() == ALIVE) {
            cleanUntil.put(killer.uuid(), fightTicks + settings.noClean() * 20L);
            killer.player().ifPresent(player -> send(player, "meetup.no-clean",
                unparsed("seconds", Integer.toString(settings.noClean()))));
        }
    }

    void cycleRadius() { radius = radius < 125 ? 125 : radius < 150 ? 150 : 100; }
    void cycleCountdown() { countdown = countdown < 15 ? 15 : countdown < 30 ? 30 : 5; }
    void toggleRerolls() { rerolls = !rerolls; }

    void cycleScenario() {
        int current = forcedScenario == null ? -1 : settings.pool().indexOf(forcedScenario);
        forcedScenario = current + 1 < settings.pool().size() ? settings.pool().get(current + 1) : null;
    }

    void forceStart(Player player) {
        if (!canConfigure(player)) {
            send(player, "meetup.host.unavailable");
        } else if (!ready(2)) {
            send(player, "meetup.host.need-players");
        } else {
            forced = true;
            session.transition(new RoundPhase(Stage.COUNTDOWN));
        }
    }

    boolean vote(Player player, Scenario option) {
        return inLobby() && entrant(player) && voting() && ballot.vote(player.getUniqueId(), option);
    }

    boolean reroll(Player player) {
        if (!rerolls || !inLobby() || !entrant(player) || !rerolled.add(player.getUniqueId())) return false;
        seeds.put(player.getUniqueId(), random.nextLong());
        return true;
    }

    MeetupKits.Loadout loadout(Player player, Scenario active) {
        long seed = seeds.computeIfAbsent(player.getUniqueId(), ignored -> random.nextLong());
        return kits.roll(seed, active, text(player, "meetup.golden-head"));
    }

    void admitted(Participant participant) {
        participant.player().ifPresent(player -> {
            if (inLobby()) {
                reset(player, 20);
                player.getInventory().clear();
                send(player, "meetup.welcome");
            } else if (!sides.containsKey(player.getUniqueId())) {
                session.eliminate(participant, EliminationCause.DISQUALIFIED);
                watch(player, arena.center());
            } else if (frozen()) {
                scatter(player);
            } else if (!player.getWorld().equals(arena.world())) {
                session.eliminate(participant, EliminationCause.FORFEIT);
                watch(player, arena.center());
            }
            sidebar(player);
        });
    }

    void departed(Player player) {
        parties.leave(player.getUniqueId());
        core.sidebars().hide(player);
        ballot.remove(player.getUniqueId());
        if (frozen()) {
            arrived.remove(player.getUniqueId());
            session.participant(player.getUniqueId())
                .ifPresent(participant -> session.eliminate(participant, EliminationCause.DISCONNECTED));
        }
    }

    void watch(Player player, Location location) {
        if (session.spectators().isSpectator(player)) player.teleportAsync(location);
    }

    void sidebar(Player player) {
        core.sidebars().show(player, p -> text(p, "meetup.sidebar.title"), this::sidebarLines, 20);
    }

    private List<Component> sidebarLines(Player player) {
        int kills = session.participant(player.getUniqueId()).map(Participant::kills).orElse(0);
        if (inLobby()) {
            return List.of(text(player, "meetup.sidebar.mode", unparsed("mode", session.mode())),
                text(player, "meetup.sidebar.waiting", unparsed("players", Integer.toString(onlineEntrants().size())),
                    unparsed("minimum", Integer.toString(settings.minimum()))),
                text(player, "meetup.sidebar.commands"));
        }
        long seconds = fightTicks / 20;
        int currentRadius = border == null ? radius : (int) Math.ceil(border.radiusAt(fightTicks));
        return List.of(text(player, "meetup.sidebar.time", unparsed("time", "%d:%02d".formatted(seconds / 60, seconds % 60))),
            text(player, "meetup.sidebar.alive", unparsed("alive", Integer.toString(remaining().size()))),
            text(player, "meetup.sidebar.kills", unparsed("kills", Integer.toString(kills))),
            text(player, "meetup.sidebar.border", unparsed("radius", Integer.toString(currentRadius))));
    }

    private List<Participant> onlineEntrants() {
        return session.alive().stream().filter(p -> p.state() == ALIVE && p.player().isPresent()).toList();
    }

    private List<Participant> remaining() {
        return session.alive().stream().filter(p -> sides.containsKey(p.uuid())).toList();
    }

    void assigned(Arrival arrival) {
        if (inLobby()) parties.arrive(arrival);
    }

    private boolean ready(int minimum) {
        var online = onlineEntrants();
        return !core.status().drainRequested() && online.size() >= minimum
            && parties.hasOpponents(online.stream().map(Participant::uuid).toList(), session.teams().teamSize());
    }

    private boolean in(Stage stage) {
        return session.currentPhase() instanceof RoundPhase phase && phase.stage == stage;
    }

    private void prepare() {
        roster = onlineEntrants();
        parties.assign(session.teams(), roster.stream().map(Participant::uuid).toList());
        scenario = forcedScenario != null ? forcedScenario : voting() ? ballot.winner(random) : null;
        var standard = settings.border();
        border = new Shrink(radius, standard.finalRadius(), standard.holdSeconds(), standard.shrinkSeconds());
        shrink = arena.prepare(border, scenario);
        session.transition(new RoundPhase(Stage.SCATTER));
    }

    private List<List<Participant>> assignSides() {
        int teamSize = session.teams().teamSize();
        if (teamSize > 1) {
            Map<String, List<Participant>> sharedGroups = new LinkedHashMap<>();
            for (Participant participant : roster) {
                String id = participant.team().map(Team::id)
                    .orElseGet(() -> participant.uuid().toString());
                sharedGroups.computeIfAbsent(id, ignored -> new ArrayList<>()).add(participant);
            }
            // The framework has assigned teams on entry to IN_GAME.
            if (sharedGroups.size() > 1) return List.copyOf(sharedGroups.values());
        }

        List<Participant> shuffled = new ArrayList<>(roster);
        Collections.shuffle(shuffled, random);
        var assignedParties = parties.groups(roster.stream().map(Participant::uuid).toList(), teamSize);
        var groups = assignedParties.isEmpty() ? Victory.group(shuffled, teamSize)
            : opposingGroups(shuffled, assignedParties, teamSize);
        if (teamSize > 1) {
            // Small lobbies still need opposing sides.
            roster.forEach(player -> session.teams().leave(player.uuid()));
            for (var group : groups) {
                var team = session.teams().create(group.getFirst().uuid());
                group.forEach(member -> session.teams().join(team, member.uuid()));
            }
        }
        return groups;
    }

    private static List<List<Participant>> opposingGroups(List<Participant> players, List<List<UUID>> parties, int size) {
        // The framework can merge a whole small roster into one team before scatter.
        var firstParty = parties.getFirst();
        var first = players.stream().filter(player -> firstParty.contains(player.uuid())).toList();
        var rest = players.stream().filter(player -> !firstParty.contains(player.uuid())).toList();
        if (rest.size() <= size) return List.of(first, rest);
        var groups = new ArrayList<List<Participant>>();
        groups.add(first);
        groups.addAll(Victory.group(rest, size));
        return groups;
    }

    private void scatter(Player player) {
        UUID uuid = player.getUniqueId();
        var location = spawns.get(uuid);
        if (location == null || arrived.contains(uuid)) return;
        player.leaveVehicle();
        player.eject();
        reset(player, scenario == Scenario.DOUBLE_HEALTH ? 40 : 20);
        loadout(player, scenario).equip(player);
        player.teleportAsync(location).whenComplete((success, error) -> {
            if (error != null) plugin.getLogger().log(Level.WARNING, "Meetup scatter failed for " + uuid, error);
            if (Boolean.TRUE.equals(success) && frozen() && player.isOnline() && participantInArena(player)) {
                arrived.add(uuid);
            }
        });
    }

    private static void reset(Player player, double maxHealth) {
        player.setGameMode(GameMode.SURVIVAL);
        var health = player.getAttribute(Attribute.MAX_HEALTH);
        if (health != null) health.setBaseValue(maxHealth);
        player.getActivePotionEffects().forEach(effect -> player.removePotionEffect(effect.getType()));
        player.setHealth(Math.min(maxHealth, health == null ? maxHealth : health.getValue()));
        player.setAbsorptionAmount(0);
        player.setFireTicks(0);
        player.setFoodLevel(20);
        player.setSaturation(20);
        player.setFallDistance(0);
        player.setExp(0);
        player.setLevel(0);
    }

    private void tickScatter(long ticks) {
        if (Victory.decide(roster, remaining(), p -> sides.get(p.uuid())).isPresent()) {
            session.transition(new EndingPhase(session, List.of()));
            return;
        }
        if (freezeAt < 0) {
            if (remaining().stream().allMatch(p -> arrived.contains(p.uuid()))) {
                freezeAt = ticks;
            } else if (ticks >= settings.scatterTimeout() * 20L) {
                broadcast("meetup.scatter-failure");
                session.transition(new EndingPhase(session, List.of()));
                return;
            } else {
                return;
            }
        }
        long elapsed = ticks - freezeAt;
        long seconds = settings.freeze() - elapsed / 20L;
        if (seconds == 0) session.transition(new RoundPhase(Stage.FIGHT));
        else if (elapsed % 20 == 0) title("meetup.freeze", seconds);
    }

    private void tickFight(long ticks) {
        fightTicks = ticks;
        if (finishIfDecided()) return;
        if (ticks == border.startsAt()) beginShrink();
        if (ticks == border.endsAt()) {
            arena.world().getWorldBorder().setSize(border.finalRadius() * 2.0);
            broadcast("meetup.finale", unparsed("low", Integer.toString(settings.minY())),
                unparsed("high", Integer.toString(settings.maxY())));
        }
        if (ticks > border.endsAt() && (ticks - border.endsAt()) % 20 == 0) {
            for (Participant p : remaining()) {
                p.player().filter(this::fighting).ifPresent(player -> {
                    double y = player.getLocation().getY();
                    if (y < settings.minY() || y > settings.maxY()) {
                        player.damage(settings.campDamage(), DamageSource.builder(DamageType.MAGIC).build());
                    }
                });
            }
        }
        if (ticks >= border.endsAt() + settings.finale() * 20L && !finishIfDecided()) {
            broadcast("meetup.time-limit");
            finish(List.of());
        }
    }

    private boolean finishIfDecided() {
        var decision = Victory.decide(roster, remaining(), p -> sides.get(p.uuid()));
        decision.ifPresent(this::finish);
        return decision.isPresent();
    }

    private void finish(List<Participant> winners) {
        var winningIds = winners.stream().map(Participant::uuid).collect(java.util.stream.Collectors.toSet());
        for (var participant : roster) {
            session.stat(participant.uuid(), "games_played", 1);
            if (!winningIds.isEmpty() && !winningIds.contains(participant.uuid())) {
                session.stat(participant.uuid(), "losses", 1);
            }
        }
        session.end(winners);
    }

    private void beginShrink() {
        shrink.tick(fightTicks);
        broadcast("meetup.border-shrinking", unparsed("radius", Integer.toString(border.finalRadius())));
    }

    Component text(Player player, String key, TagResolver... tags) {
        return core.messages().translate(player, key, tags);
    }

    void send(Player player, String key, TagResolver... tags) {
        core.messages().send(player, key, tags);
    }

    private void broadcast(String key, TagResolver... tags) {
        Bukkit.getOnlinePlayers().forEach(player -> send(player, key, tags));
    }

    private void title(String key, long seconds) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.showTitle(Title.title(text(player, key, unparsed("seconds", Long.toString(seconds))), Component.empty()));
        }
    }

    private final class RoundPhase implements Phase {
        private final Stage stage;

        RoundPhase(Stage stage) { this.stage = stage; }

        @Override
        public String id() { return stage.name().toLowerCase(java.util.Locale.ROOT); }

        @Override
        public GameState gameState() { return stage.state; }

        @Override
        public void onEnter() {
            switch (stage) {
                case WAITING -> forced = false;
                case COUNTDOWN -> title("meetup.countdown", countdown);
                case SCATTER -> {
                    core.menus().closeAll();
                    var groups = assignSides();
                    for (int i = 0; i < groups.size(); i++) {
                        for (var member : groups.get(i)) sides.put(member.uuid(), i);
                    }
                    spawns = arena.scatter(groups, radius, random);
                    for (Player player : Bukkit.getOnlinePlayers()) {
                        if (scenario != null) send(player, "meetup.selected",
                            Placeholder.component("scenario", text(player, scenario.key() + ".name")));
                        player.clearTitle();
                        if (sides.containsKey(player.getUniqueId())) {
                            scatter(player);
                            if (alliedSize(player) > 1) {
                                var allies = roster.stream().filter(p -> !p.uuid().equals(player.getUniqueId())
                                        && sides.get(p.uuid()).equals(sides.get(player.getUniqueId())))
                                    .map(Participant::name).collect(Collectors.joining(", "));
                                send(player, "meetup.allies", unparsed("names", allies));
                            }
                        } else watch(player, arena.center());
                    }
                }
                case FIGHT -> {
                    for (Player player : Bukkit.getOnlinePlayers()) player.clearTitle();
                    broadcast("meetup.fight");
                    if (border.holdSeconds() == 0) beginShrink();
                }
            }
        }

        @Override
        public void onTick(long ticks) {
            switch (stage) {
                case WAITING -> {
                    if (autoStart && ready(settings.minimum())) session.transition(new RoundPhase(Stage.COUNTDOWN));
                }
                case COUNTDOWN -> {
                    if (!ready(forced ? 2 : settings.minimum())) {
                        broadcast("meetup.countdown-cancelled");
                        session.transition(initial());
                    } else if (ticks >= countdown * 20L) {
                        prepare();
                    } else if (ticks % 20 == 0) {
                        title("meetup.countdown", countdown - ticks / 20L);
                    }
                }
                case SCATTER -> tickScatter(ticks);
                case FIGHT -> tickFight(ticks);
            }
        }

        private long alliedSize(Player player) {
            return sides.values().stream().filter(side -> side.equals(sides.get(player.getUniqueId()))).count();
        }
    }
}
