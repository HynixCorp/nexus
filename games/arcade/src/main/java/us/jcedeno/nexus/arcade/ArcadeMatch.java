package us.jcedeno.nexus.arcade;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.stream.Collectors;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;
import us.jcedeno.nexus.arcade.ArcadeSettings.Mode;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.participant.Participant.State;
import us.jcedeno.nexus.game.phase.EndingPhase;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Bridges the Arcade rotation to one platform match, including hosting, AFK and spectator handling. */
final class ArcadeMatch {
    final JavaPlugin plugin;
    final GameSession session;
    final NexusApi api;
    final ArcadeSettings settings;
    final ArcadeArena arena;
    final boolean mixed;

    private final Location lobby;
    private final Random seeds;
    private final boolean custom;
    private final long countdown;
    private final long intermission;
    private final long afkLimit;
    private final Map<UUID, Long> activity = new LinkedHashMap<>();
    private final Set<UUID> entrants = new LinkedHashSet<>();
    private final Set<UUID> afk = new LinkedHashSet<>();
    private List<Mode> rotation;
    private PartyScores scores;
    private long clock;
    private long nextRound;
    private boolean hostRequested;
    private boolean setup;
    private boolean failed;
    private int index;
    private Microgame round;

    ArcadeMatch(JavaPlugin plugin, GameSession session, NexusApi api, ArcadeSettings settings) {
        this.plugin = plugin;
        this.session = session;
        this.api = api;
        this.settings = settings;
        this.mixed = settings.mode().equals("mixed");
        this.rotation = settings.rotation();
        this.custom = api.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
        this.lobby = plugin.getServer().getWorlds().getFirst().getSpawnLocation();
        this.countdown = settings.ticks("game.countdown-seconds", 0, 120);
        this.intermission = settings.ticks("arcade.intermission-seconds", 1, 30);
        this.afkLimit = settings.ticks("arcade.afk-seconds", 0, 600);
        long seed = settings.seed();
        this.seeds = new Random(seed);
        int radius = java.util.Arrays.stream(Mode.values()).mapToInt(settings::radius).max().orElseThrow();
        this.arena = new ArcadeArena(plugin, settings.integer("arcade.arena-height", 32, 220),
            radius, settings.integer("arcade.blocks-per-tick", 128, 4096));
        try {
            for (Mode mode : Mode.values()) {
                create(mode, new Random(seed)).build();
            }
            settings.points();
        } catch (RuntimeException error) {
            arena.close();
            throw error;
        }
        plugin.getLogger().info("Arcade arena seed " + seed);
        api.status().metadata("map", "Procedural");
    }

    private Microgame create(Mode mode, Random random) {
        return switch (mode) {
            case BLOCKPARTY -> new BlockParty(this, random);
            case PROPHUNT -> new PropHunt(this, random);
            case HOLEINTHEWALL -> new HoleInTheWall(this, random);
            case ZOMBIES -> new Zombies(this, random);
            case PAINTBALL -> new Paintball(this, random);
            case QUAKE -> new Quake(this, random);
            case DRAGONESCAPE -> new DragonEscape(this, random);
        };
    }

    Phase waiting() {
        return new LobbyPhase(false);
    }

    private final class LobbyPhase implements Phase {
        private final boolean starting;

        LobbyPhase(boolean starting) {
            this.starting = starting;
        }

        @Override public String id() { return starting ? "arcade-countdown" : "arcade-waiting"; }
        @Override public GameState gameState() {
            return starting ? GameState.GAME_STATE_STARTING : GameState.GAME_STATE_WAITING;
        }

        @Override public void onTick(long ticks) {
            if (failed) {
                return;
            }
            try {
                if (!arena.preload()) {
                    return;
                }
            } catch (RuntimeException error) {
                fail(error);
                return;
            }
            boolean ready = available().size() >= session.definition().minPlayers() && !api.status().drainRequested();
            if (!starting) {
                if (ready && (!custom || hostRequested)) {
                    session.transition(new LobbyPhase(true));
                }
            } else if (!ready) {
                cancelCountdown();
            } else if (ticks >= countdown) {
                session.transition(new PlayPhase());
            } else if ((ticks - 1) % 20 == 0) {
                announce("countdown", number("seconds", (countdown - ticks + 19) / 20));
            }
        }
    }

    private final class PlayPhase implements Phase {
        @Override public String id() { return "arcade-rotation"; }
        @Override public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }

        @Override public void onEnter() {
            entrants.addAll(available());
            entrants.forEach(id -> stat(id, "games_played", 1));
            scores = new PartyScores(entrants, settings.points());
        }

        @Override public void onTick(long ticks) {
            clock = ticks;
            try {
                play();
            } catch (RuntimeException error) {
                fail(error);
            }
        }

        @Override public void onExit() {
            releaseRound();
        }
    }

    private void play() {
        if (round == null) {
            if (clock < nextRound) {
                return;
            }
            var ready = availableEntrants();
            if (index == rotation.size() || ready.size() < 2) {
                end(mixed ? podium(ready) : Set.of());
                return;
            }
            round = create(rotation.get(index++), new Random(seeds.nextLong()));
            round.build();
            arena.prepare(round.layout);
            setup = true;
        }
        if (setup) {
            if (!arena.build()) {
                return;
            }
            setup = false;
            var ready = availableEntrants();
            if (ready.size() < 2) {
                end(mixed ? podium(ready) : Set.of());
                return;
            }
            activity.clear();
            ready.forEach(id -> activity.put(id, clock));
            api.status().metadata("arcade.current-game", round.mode.id());
            announceGame("round", round.mode, number("index", index), number("total", rotation.size()));
            round.begin(ready);
            for (Player viewer : plugin.getServer().getOnlinePlayers()) {
                if (!round.active.contains(viewer.getUniqueId())) {
                    spectate(viewer);
                    round.viewer(viewer);
                }
            }
            return;
        }
        if (round.outcome == null) {
            if (afkLimit > 0 && clock % 20 == 0) {
                for (Player player : round.players()) {
                    UUID id = player.getUniqueId();
                    if (round.canWait(player)) {
                        activity.put(id, clock);
                    } else if (clock - activity.getOrDefault(id, clock) >= afkLimit) {
                        afk.add(id);
                        round.withdraw(id);
                        spectate(player);
                        tell(player, "afk");
                    }
                }
            }
            round.advance();
        }
        if (round.outcome != null) {
            completeRound();
        }
    }

    private void completeRound() {
        var result = round.outcome;
        var winners = new LinkedHashSet<>(result.winners());
        winners.retainAll(availableEntrants());
        if (!mixed) {
            end(winners);
            return;
        }
        scores.add(winners, result.performance(), result.bonus()).forEach((id, points) -> {
            if (points > 0) {
                stat(id, "points", points);
                online(id).ifPresent(player -> tell(player, "points", number("points", points),
                    number("total", scores.points(id))));
            }
        });
        if (index == rotation.size()) {
            end(podium(availableEntrants()));
        } else {
            announceGame(winners.isEmpty() ? "round-draw" : "round-winners", round.mode,
                Placeholder.unparsed("names", names(winners)));
            releaseRound();
            api.status().metadata("arcade.current-game", "intermission");
            nextRound = clock + intermission;
        }
    }

    private Collection<UUID> podium(Collection<UUID> ready) {
        var podium = scores.podium(ready);
        if (!podium.isEmpty()) {
            announce("podium");
            for (var position : podium) {
                announce("placement", number("rank", position.rank()), name(names(List.of(position.player()))),
                    number("points", position.points()));
            }
        }
        return podium.stream().filter(position -> position.rank() == 1).map(PartyScores.Placement::player).toList();
    }

    private void end(Collection<UUID> winningIds) {
        var winners = winningIds.stream().map(session::participant).flatMap(Optional::stream).toList();
        var celebration = Duration.ofSeconds(GameSettings.of(session).integer("game.recycle-seconds", 15, 0, 3600));
        releaseRound();
        api.cosmetics().victory(winners.stream().flatMap(p -> p.player().stream()).toList(), celebration);
        session.end(winners);
    }

    private void releaseRound() {
        if (round == null) {
            return;
        }
        round.close();
        round = null;
        arena.clearEntities();
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            if (player.getWorld() == arena.world()) {
                prepareLobby(player);
            }
        }
    }

    void fail(RuntimeException error) {
        failed = true;
        plugin.getLogger().log(Level.SEVERE, "Arcade match failed", error);
        announce("failed");
        session.transition(new EndingPhase(session, List.of()) {
            @Override public void onEnter() {
                session.recycle(Duration.ofSeconds(3));
            }
        });
    }

    void close() {
        if (round != null) {
            round.close();
            round = null;
        }
        arena.close();
    }

    Microgame playing() {
        return setup || round == null || round.outcome != null ? null : round;
    }

    private List<UUID> available() {
        return session.alive().stream().filter(p -> p.state() == State.ALIVE && p.player().isPresent())
            .map(Participant::uuid).toList();
    }

    private List<UUID> availableEntrants() {
        return available().stream().filter(entrants::contains).filter(id -> !afk.contains(id)).toList();
    }

    Optional<Player> online(UUID id) {
        return session.participant(id).flatMap(Participant::player);
    }

    void activity(Player player) {
        if (round != null && round.playing(player)) {
            activity.put(player.getUniqueId(), clock);
        }
    }

    void join(Player player) {
        var current = playing();
        if (current != null) {
            spectate(player);
            current.viewer(player);
        } else {
            prepareLobby(player);
        }
        if (host(player) && session.state() == GameState.GAME_STATE_WAITING) {
            tell(player, mixed ? "host.rotation-controls" : "host.controls");
        }
        api.sidebars().show(player, viewer -> text(viewer, "title"), viewer -> {
            var game = round;
            if (game != null) {
                return List.of(text(viewer, "sidebar.game", gameName(viewer, game.mode)),
                    text(viewer, "sidebar.active", number("count", game.active.size())),
                    text(viewer, "sidebar.points", number("points", scores.points(viewer.getUniqueId()))));
            }
            return List.of(text(viewer, "sidebar.waiting", number("count", available().size()),
                number("min", session.definition().minPlayers())));
        }, 20);
    }

    void quit(Player player) {
        if (round != null) {
            round.withdraw(player.getUniqueId());
        }
        activity.remove(player.getUniqueId());
        api.sidebars().hide(player);
    }

    void prepareLobby(Player player) {
        player.teleport(lobby);
        player.getInventory().clear();
        clearEffects(player);
        if (session.participant(player.getUniqueId()).map(Participant::state).orElse(State.SPECTATING) == State.ALIVE
            && !afk.contains(player.getUniqueId())) {
            session.spectators().remove(player);
            player.setGameMode(GameMode.ADVENTURE);
        }
    }

    void spawn(Player player, Location target) {
        session.spectators().remove(player);
        player.setGameMode(GameMode.ADVENTURE);
        player.getInventory().clear();
        player.getInventory().setHeldItemSlot(0);
        clearEffects(player);
        player.teleport(target);
        player.setVelocity(new Vector());
        player.setHealth(player.getAttribute(Attribute.MAX_HEALTH).getValue());
        player.setFoodLevel(20);
        player.setFireTicks(0);
        player.setFallDistance(0);
    }

    private static void clearEffects(Player player) {
        player.getActivePotionEffects().forEach(effect -> player.removePotionEffect(effect.getType()));
    }

    void spectate(Player player) {
        player.getInventory().clear();
        clearEffects(player);
        session.spectators().makeSpectator(player);
        player.setSpectatorTarget(null);
        player.teleport(arena.overlook());
    }

    boolean host(Player player) {
        return custom && (player.hasPermission("nexus.arcade.host")
            || api.context().ownerUuid().filter(player.getUniqueId().toString()::equalsIgnoreCase).isPresent());
    }

    int hostStart(Player player) {
        if (!host(player) || session.state() != GameState.GAME_STATE_WAITING || failed || api.status().drainRequested()) {
            return unavailable(player);
        }
        if (available().size() < session.definition().minPlayers()) {
            tell(player, "host.minimum", number("count", session.definition().minPlayers()));
            return 0;
        }
        hostRequested = true;
        tell(player, "host.requested");
        return 1;
    }

    int hostCancel(Player player) {
        if (!host(player) || !hostRequested || session.state() == GameState.GAME_STATE_IN_GAME
            || session.state() == GameState.GAME_STATE_ENDING) {
            return unavailable(player);
        }
        cancelCountdown();
        return 1;
    }

    private void cancelCountdown() {
        hostRequested = false;
        announce("countdown-cancelled");
        session.transition(waiting());
    }

    int hostRotation(Player player, String value) {
        if (!host(player) || !mixed || session.state() != GameState.GAME_STATE_WAITING || hostRequested) {
            return unavailable(player);
        }
        try {
            rotation = Mode.rotation(value);
        } catch (IllegalArgumentException error) {
            tell(player, "host.invalid-rotation", Placeholder.unparsed("games", String.join(", ", Mode.ids())));
            return 0;
        }
        return describeRotation(player);
    }

    int describeRotation(Player player) {
        tell(player, "host.rotation", Placeholder.unparsed("games",
            rotation.stream().map(Mode::id).collect(Collectors.joining(", "))));
        return 1;
    }

    private int unavailable(Player player) {
        tell(player, "host.unavailable");
        return 0;
    }

    void stat(UUID player, String key, long value) {
        session.stat(player, key, value);
    }

    Component text(Player viewer, String key, TagResolver... tags) {
        return api.messages().translate(viewer, "arcade." + key, tags);
    }

    void tell(Player viewer, String key, TagResolver... tags) {
        viewer.sendMessage(text(viewer, key, tags));
    }

    void announce(String key, TagResolver... tags) {
        plugin.getServer().getOnlinePlayers().forEach(player -> tell(player, key, tags));
    }

    private String names(Collection<UUID> ids) {
        return ids.stream().map(session::participant).flatMap(Optional::stream).map(Participant::name)
            .collect(Collectors.joining(", "));
    }

    private void announceGame(String key, Mode mode, TagResolver... tags) {
        plugin.getServer().getOnlinePlayers().forEach(viewer ->
            tell(viewer, key, TagResolver.resolver(TagResolver.resolver(tags), gameName(viewer, mode))));
    }

    private TagResolver gameName(Player viewer, Mode mode) {
        return Placeholder.component("game", text(viewer, "games." + mode.id()));
    }

    static TagResolver name(String name) {
        return Placeholder.unparsed("name", name);
    }

    static TagResolver number(String key, long value) {
        return Placeholder.unparsed(key, Long.toString(value));
    }
}
