package us.jcedeno.nexus.bridge;

import java.time.Duration;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.title.Title;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffect;
import org.bukkit.util.Vector;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.game.GameMessages;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.CountdownPhase;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.phase.WaitingPhase;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;

final class BridgeMatch {
    private enum RoundState { RESETTING, CAGED, LIVE, COMPLETE }

    private final GameSession session;
    private final NexusApi api;
    private final BridgeSettings settings;
    private final BridgeArena arena;
    private final BridgeKit kit;
    private final GameMessages messages;
    private final BridgeEvents events;
    private final BridgeRatings ratings;
    private final boolean custom;
    private final Map<Side, Integer> goals = new EnumMap<>(Side.class);
    private final Map<UUID, Long> arrows = new HashMap<>();
    private final Map<UUID, Integer> spawnedRound = new HashMap<>();
    private BridgeTeams teams;
    private RoundState roundState = RoundState.RESETTING;
    private boolean ready;
    private boolean hostRequested;
    private boolean overtime;
    private int round;
    private long clock;
    private long cage;
    private long playTicks;

    BridgeMatch(GameSession session, NexusApi api, BridgeSettings settings, BridgeArena arena, BridgeRatings ratings, BridgeKit kit) {
        this.session = session;
        this.api = api;
        this.settings = settings;
        this.arena = arena;
        this.ratings = ratings;
        custom = api.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
        this.kit = kit;
        messages = new GameMessages(session.plugin());
        events = new BridgeEvents(this);
        for (Side side : Side.values()) goals.put(side, 0);
        session.plugin().getServer().getPluginManager().registerEvents(events, session.plugin());
    }

    Phase waiting() {
        return new WaitingPhase(session, this::play) {
            @Override public void onTick(long ticks) {
                if (!ready) {
                    try {
                        ready = arena.prepare();
                    } catch (RuntimeException error) {
                        session.plugin().getLogger().log(Level.SEVERE, "Could not prepare Bridge arena", error);
                        session.end(List.of());
                        return;
                    }
                }
                if (!ready || !canStart() || (custom && !hostRequested)) return;
                session.transition(new CountdownPhase(session, BridgeMatch.this::waiting, BridgeMatch.this::play) {
                    @Override public void onTick(long ticks) {
                        if (canStart()) super.onTick(ticks);
                        else {
                            hostRequested = false;
                            session.transition(BridgeMatch.this.waiting());
                        }
                    }
                });
            }
        };
    }

    private boolean canStart() {
        var enrolled = session.alive();
        return session.tournamentReady() && !api.status().drainRequested() && enrolled.size() >= settings.minimum()
            && enrolled.stream().allMatch(p -> p.state() == Participant.State.ALIVE);
    }

    private Phase play() {
        session.assignTournamentTeams();
        teams = BridgeTeams.plan(session);
        return new Phase() {
            @Override public String id() { return "bridge"; }
            @Override public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }
            @Override public void onEnter() { begin(); }
            @Override public void onTick(long ticks) { tick(ticks); }
            @Override public void onExit() { events.clearProjectiles(); }
        };
    }

    private void begin() {
        teams.apply(session);
        for (Side side : Side.values()) {
            for (Participant player : teams.roster(side)) {
                session.stat(player.uuid(), "games_played", 1);
            }
        }
        clock = settings.matchSeconds() * 20L;
        prepareRound();
        session.plugin().getServer().getOnlinePlayers().stream()
            .filter(p -> side(p) == null).forEach(p -> p.teleport(arena.spectator()));
        messages.broadcast(mutatorKey());
    }

    private void tick(long ticks) {
        playTicks = ticks;
        boolean red = inContention(Side.RED);
        boolean blue = inContention(Side.BLUE);
        if (!red || !blue) {
            finish(red == blue ? null : red ? Side.RED : Side.BLUE);
            return;
        }
        switch (roundState) {
            case RESETTING -> {
                if (arena.resetBlocks()) closeCages();
            }
            case CAGED -> {
                if (--cage == 0) release();
                else if (cage % 20 == 0) announceCage();
            }
            case LIVE -> {
                refillArrows();
                if (--clock == 0) timeExpired();
            }
            case COMPLETE -> { }
        }
        if (ticks % 20 == 0) {
            events.pruneProjectiles();
            updateTeamTags();
        }
    }

    private void updateTeamTags() {
        for (var viewer : arena.world().getPlayers()) {
            for (Side side : Side.values()) {
                var row = viewer.getScoreboard().getEntryTeam(teams.roster(side).getFirst().name());
                if (row == null || !row.getName().startsWith("nxgame_")) continue;
                var prefix = teamName(viewer, side).append(Component.space());
                if (row.color() != side.textColor) row.color(side.textColor);
                if (!row.prefix().equals(prefix)) row.prefix(prefix);
            }
        }
    }

    private void timeExpired() {
        int score = Integer.compare(goals(Side.RED), goals(Side.BLUE));
        if (score != 0) {
            finish(score > 0 ? Side.RED : Side.BLUE);
        } else if (!overtime) {
            overtime = true;
            clock = settings.overtimeSeconds() * 20L;
            messages.broadcast("bridge.overtime");
            prepareRound();
        } else {
            long redKills = kills(Side.RED);
            long blueKills = kills(Side.BLUE);
            finish(redKills == blueKills ? null : redKills > blueKills ? Side.RED : Side.BLUE);
        }
    }

    private long kills(Side side) {
        return teams.roster(side).stream().mapToLong(p -> p.stat("kills")).sum();
    }

    private boolean inContention(Side side) {
        return teams.roster(side).stream().anyMatch(p -> p.state() == Participant.State.ALIVE
            || p.state() == Participant.State.DISCONNECTED);
    }

    private void prepareRound() {
        roundState = RoundState.RESETTING;
        round++;
        session.participants().forEach(player -> session.consumeHitHistory(player.uuid()));
        arrows.clear();
        events.clearProjectiles();
        for (Side side : Side.values()) {
            var online = teams.roster(side).stream().flatMap(p -> p.player().stream()).filter(this::participant).toList();
            var style = online.isEmpty() ? Material.GLASS.createBlockData() : api.cosmetics().cageBlock(online.getFirst());
            arena.cage(side, style != null && style.getMaterial().isSolid() ? style : Material.GLASS.createBlockData());
            online.forEach(this::spawn);
        }
    }

    private void closeCages() {
        roundState = RoundState.CAGED;
        cage = settings.cageSeconds() * 20L;
        if (cage == 0) release();
        else announceCage();
    }

    private void announceCage() {
        var remaining = number("seconds", seconds(cage));
        for (Player player : arena.world().getPlayers()) {
            player.showTitle(Title.title(text(player, "bridge.countdown", remaining), text(player, "bridge.status.cages", remaining)));
            player.playSound(player, Sound.BLOCK_NOTE_BLOCK_PLING, 0.6f, 1f);
        }
    }

    private void release() {
        arena.openCages();
        roundState = RoundState.LIVE;
        messages.broadcast("bridge.status.play");
    }

    private void refillArrows() {
        var pending = arrows.entrySet().iterator();
        while (pending.hasNext()) {
            var entry = pending.next();
            if (entry.getValue() > playTicks) continue;
            var player = session.plugin().getServer().getPlayer(entry.getKey());
            if (player != null && active(player) && !player.isDead()) {
                kit.refillArrow(player);
                pending.remove();
            }
        }
    }

    void arrowFired(Player player) {
        arrows.put(player.getUniqueId(), playTicks + settings.arrowSeconds() * 20L);
    }

    boolean active(Player player) {
        return roundState == RoundState.LIVE && arena.world().equals(player.getWorld()) && participant(player);
    }

    private boolean participant(Player player) {
        return side(player) != null && session.participant(player.getUniqueId())
            .filter(p -> p.state() == Participant.State.ALIVE).isPresent();
    }

    Side side(Player player) {
        return teams == null ? null : teams.side(player.getUniqueId());
    }

    BridgeArena arena() {
        return arena;
    }

    void entered(Player player) {
        api.sidebars().show(player, viewer -> text(viewer, "bridge.title"), this::sidebar, 10);
        if (ratings != null) ratings.load(player.getUniqueId());
        if (teams == null || !ready) return;
        if (!participant(player) || roundState == RoundState.COMPLETE) {
            player.teleport(arena.spectator());
        } else if (spawnedRound.getOrDefault(player.getUniqueId(), 0) != round || !arena.world().equals(player.getWorld())) {
            spawn(player);
        }
    }

    void left(Player player) {
        kit.quit(player);
        api.sidebars().hide(player);
    }

    void moved(Player player, Location destination) {
        if (!active(player) || player.isDead()) return;
        var goal = arena.goalAt(destination);
        if (goal != null && goal == side(player).opponent()) {
            score(player, goal);
        } else if (goal != null || arena.fallen(destination)) {
            if (goal != null) player.sendActionBar(text(player, "bridge.own-goal"));
            recordDeath(player, destination);
            spawn(player);
        }
    }

    private void score(Player player, Side target) {
        Side scoring = target.opponent();
        int score = goals.merge(scoring, 1, Integer::sum);
        session.stat(player.getUniqueId(), "goals", 1);
        api.cosmetics().objective(player, arena.goal(target), "goal");
        for (Player viewer : session.plugin().getServer().getOnlinePlayers()) {
            viewer.sendMessage(text(viewer, "bridge.goal", Placeholder.component("team", teamName(viewer, scoring)),
                Placeholder.unparsed("player", player.getName())));
        }
        if (overtime || score >= settings.goals()) finish(scoring);
        else prepareRound();
    }

    void recordDeath(Player player, Location location) {
        var participant = session.participant(player.getUniqueId()).orElseThrow();
        session.stat(participant.uuid(), "deaths", 1);
        var attackers = session.consumeHitHistory(participant.uuid());
        Optional<Participant> killer = Optional.empty();
        if (!attackers.isEmpty()) {
            UUID first = attackers.getFirst();
            session.stat(first, "kills", 1);
            killer = session.participant(first);
            for (UUID assist : attackers.subList(1, attackers.size())) session.stat(assist, "assists", 1);
        }
        api.cosmetics().death(player, location);
        killer.flatMap(Participant::player).ifPresent(attacker -> api.cosmetics().kill(attacker, player, location, false));
        messages.death(participant.name(), killer.map(Participant::name));
    }

    void creditKnockback(Player attacker, Player victim) {
        session.recordKnockback(attacker, victim);
    }

    private void spawn(Player player) {
        if (player.isDead()) return;
        player.teleport(spawnPoint(player));
        equip(player);
    }

    Location spawnPoint(Player player) {
        Side side = side(player);
        return arena.spawn(side, teams.seat(side, player.getUniqueId()), teams.roster(side).size());
    }

    void equip(Player player) {
        player.setGameMode(GameMode.SURVIVAL);
        player.setVelocity(new Vector());
        player.setFallDistance(0);
        player.setNoDamageTicks(0);
        player.setFireTicks(0);
        player.setFreezeTicks(0);
        player.setAbsorptionAmount(0);
        player.getActivePotionEffects().stream().map(PotionEffect::getType).forEach(player::removePotionEffect);
        player.setHealth(player.getAttribute(Attribute.MAX_HEALTH).getValue());
        player.setFoodLevel(20);
        player.setSaturation(20);
        kit.apply(player, side(player), settings.mutator(), overtime);
        spawnedRound.put(player.getUniqueId(), round);
        arrows.remove(player.getUniqueId());
    }

    private void finish(Side winner) {
        roundState = RoundState.COMPLETE;
        var winners = winner == null ? List.<Participant>of() : teams.roster(winner);
        if (winner != null) {
            for (Participant p : teams.roster(winner.opponent())) session.stat(p.uuid(), "losses", 1);
        }
        var online = winners.stream().flatMap(p -> p.player().stream()).toList();
        var duration = Duration.ofSeconds(GameSettings.of(session).integer("game.recycle-seconds", 10, 0, 3600));
        api.cosmetics().victory(online, duration);
        session.end(winners);
    }

    boolean complete() {
        return roundState == RoundState.COMPLETE;
    }

    NexusApi api() {
        return api;
    }

    boolean host(Player player) {
        return custom && (player.hasPermission("nexus.bridge.host") || api.context().ownerUuid()
            .filter(player.getUniqueId()::equals).isPresent());
    }

    int start(Player player) {
        if (!host(player) || session.state() != GameState.GAME_STATE_WAITING || api.status().drainRequested())
            return tell(player, "bridge.host.unavailable");
        if (!canStart()) return tell(player, "bridge.host.minimum", number("count", settings.minimum()));
        hostRequested = true;
        return tell(player, "bridge.host.requested");
    }

    int cancel(Player player) {
        if (!host(player) || (!pregame() || (!hostRequested && session.state() != GameState.GAME_STATE_STARTING)))
            return tell(player, "bridge.host.unavailable");
        hostRequested = false;
        if (session.state() == GameState.GAME_STATE_STARTING) session.transition(waiting());
        return tell(player, "bridge.host.cancelled");
    }

    boolean pregame() {
        return session.state() == GameState.GAME_STATE_WAITING || session.state() == GameState.GAME_STATE_STARTING;
    }

    int layout(Player player, String value) {
        if (value == null) {
            return tell(player, "bridge.layout.current", number("slot", kit.selected(player) + 1),
                number("total", Math.max(1, kit.writableSlots(player))), Placeholder.unparsed("slots", kit.layout(player)));
        }
        if (!pregame()) return tell(player, "bridge.layout.locked");
        if (!BridgeKit.validLayout(value)) return tell(player, "bridge.layout.invalid");
        if (kit.writableSlots(player) == 0) return tell(player, "bridge.layout.unavailable");
        Schedulers.onMain(session.plugin(), kit.save(player, value), (saved, failure) -> {
            if (player.isOnline()) tell(player, failure == null ? "bridge.layout.saved" : "bridge.layout.unsaved");
        });
        return 1;
    }

    int selectLayout(Player player, int slot) {
        if (!pregame()) return tell(player, "bridge.layout.locked");
        if (kit.writableSlots(player) == 0) return tell(player, "bridge.layout.unavailable");
        if (!kit.select(player, slot - 1)) {
            return tell(player, "bridge.layout.invalid-slot", number("total", kit.writableSlots(player)));
        }
        return layout(player, null);
    }

    private List<Component> sidebar(Player viewer) {
        var lines = new java.util.ArrayList<Component>();
        String mode = custom ? "custom" : settings.ranked() ? "ranked" : "casual";
        lines.add(text(viewer, "bridge.mode." + mode, number("size", settings.teamSize())));
        if (teams == null) {
            lines.add(text(viewer, !ready ? "bridge.status.building" : custom ? "bridge.status.host" : "bridge.status.waiting"));
            lines.add(text(viewer, "bridge.counts", number("current", session.alive().size()), number("capacity", session.capacity())));
        } else {
            lines.add(dots(viewer, Side.RED));
            lines.add(dots(viewer, Side.BLUE));
            long seconds = seconds(clock);
            String time = String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
            lines.add(text(viewer, overtime ? "bridge.overtime-time" : "bridge.time", Placeholder.unparsed("clock", time)));
            lines.add(text(viewer, "bridge.kills", number("kills",
                session.participant(viewer.getUniqueId()).map(p -> p.stat("kills")).orElse(0L))));
            if (roundState != RoundState.LIVE) {
                lines.add(text(viewer, switch (roundState) {
                    case CAGED -> "bridge.status.cages";
                    case RESETTING -> "bridge.status.resetting";
                    case COMPLETE -> "bridge.status.victory";
                    case LIVE -> throw new IllegalStateException("No live status line");
                }, number("seconds", seconds(cage))));
            }
        }
        if (settings.ranked()) {
            var rating = ratings == null ? null : ratings.rating(viewer.getUniqueId());
            lines.add(rating == null ? text(viewer, "bridge.ranked-unavailable")
                : text(viewer, "bridge.rating", number("rating", rating.getRating())));
        }
        return lines;
    }

    private int goals(Side side) {
        return goals.get(side);
    }

    private Component dots(Player player, Side side) {
        int score = goals(side);
        return text(player, "bridge.dots", Placeholder.component("team", teamName(player, side)),
            Placeholder.component("filled", Component.text("●".repeat(score), side.textColor)),
            Placeholder.component("open_dots", Component.text("○".repeat(Math.max(0, settings.goals() - score)), NamedTextColor.DARK_GRAY)));
    }

    private Component teamName(Player viewer, Side side) {
        return text(viewer, "bridge." + side.id);
    }

    private String mutatorKey() {
        return "bridge.mutator." + settings.mutator().name().toLowerCase(Locale.ROOT);
    }

    private Component text(Player player, String key, TagResolver... args) {
        return messages.text(player, key, args);
    }

    private int tell(Player player, String key, TagResolver... args) {
        player.sendMessage(text(player, key, args));
        return 1;
    }

    private static TagResolver number(String key, long value) {
        return Placeholder.unparsed(key, Long.toString(value));
    }

    private static long seconds(long ticks) {
        return Math.ceilDiv(ticks, 20);
    }
}
