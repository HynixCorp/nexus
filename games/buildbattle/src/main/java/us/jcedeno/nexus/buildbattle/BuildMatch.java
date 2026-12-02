package us.jcedeno.nexus.buildbattle;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed;
import static us.jcedeno.nexus.buildbattle.BuildText.number;

import io.papermc.paper.event.player.AsyncChatEvent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.random.RandomGenerator;
import java.util.stream.Collectors;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.team.Team;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Runs one hosted or queued Build Battle match on the server thread. */
final class BuildMatch {
    private enum Stage {
        WAITING(GameState.GAME_STATE_WAITING),
        COUNTDOWN(GameState.GAME_STATE_STARTING),
        BALLOT(GameState.GAME_STATE_IN_GAME),
        BUILD(GameState.GAME_STATE_IN_GAME),
        REVIEW(GameState.GAME_STATE_IN_GAME),
        GUESS(GameState.GAME_STATE_IN_GAME),
        PODIUM(GameState.GAME_STATE_ENDING),
        HIGHLIGHT(GameState.GAME_STATE_ENDING);

        final GameState state;

        Stage(GameState state) { this.state = state; }
    }

    private record Result(List<UUID> players, Plot plot, int points) {}

    private final JavaPlugin plugin;
    private final GameSession session;
    private final NexusApi api;
    private final BuildSettings settings;
    private final PlotBoard board;
    private final BuildText text;
    private final ThemeHistory history;
    private final ThemeDeck officialThemes;
    private final Location lobby;
    private final RandomGenerator random = RandomGenerator.getDefault();
    private final boolean custom;
    private final Set<UUID> moving = new HashSet<>();
    private final Map<UUID, Participant> entrants = new LinkedHashMap<>();
    private final Map<UUID, Plot> ownedPlots = new HashMap<>();
    private final Map<UUID, Integer> guessScores = new HashMap<>();
    private final List<Plot> plots = new ArrayList<>();
    private final List<UUID> builderOrder = new ArrayList<>();
    private final List<Display> labels = new ArrayList<>();
    private Stage stage = Stage.WAITING;
    private ThemeDeck themes;
    private ThemeDeck.Ballot ballot;
    private ThemeDeck.Theme theme;
    private List<Plot> tour = List.of();
    private int visit;
    private Plot viewing;
    private int nextBuilder;
    private long roundStarted;
    private volatile GuessRound round;
    private List<Result> results = List.of();
    private boolean hostRequested;
    private boolean disposed;
    private int historyRevision;

    BuildMatch(JavaPlugin plugin, GameSession session, NexusApi api, BuildSettings settings, List<ThemeDeck.Theme> themes) {
        this.plugin = plugin;
        this.session = session;
        this.api = api;
        this.settings = settings;
        this.board = new PlotBoard(plugin, settings.plot(), session.capacity());
        this.text = new BuildText(api);
        this.history = ThemeHistory.open(plugin, api.standalone(), settings.recent());
        this.officialThemes = new ThemeDeck(themes, settings.recent(), List.of());
        applyHistory(history.load());
        this.themes = officialThemes;
        custom = api.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
        if (custom) {
            var configured = api.context().settings().getOrDefault("buildbattle.themes", "");
            if (!configured.isBlank()) this.themes = customDeck(configured);
        }
        // Detect a missing difficulty pool before opening admission.
        officialThemes.choices(settings.mode(), false, 3, random);
        World world = plugin.getServer().getWorlds().getFirst();
        lobby = world.getSpawnLocation();
        world.setTime(Plot.DAY);
        world.addPluginChunkTicket(lobby.getBlockX() >> 4, lobby.getBlockZ() >> 4, plugin);
        api.status().metadata("map", "Procedural plots");
    }

    Phase waiting() { return phase(Stage.WAITING); }

    private Phase phase(Stage destination) {
        return new Phase() {
            @Override public String id() { return destination.name().toLowerCase(Locale.ROOT); }
            @Override public GameState gameState() { return destination.state; }

            @Override public void onEnter() {
                stage = destination;
                switch (destination) {
                    case WAITING -> hostRequested = false;
                    case COUNTDOWN -> broadcast("countdown", number("seconds", settings.countdown()));
                    case BALLOT -> openBallot();
                    case BUILD -> openBuild();
                    case REVIEW -> openReview();
                    case GUESS -> openGuess();
                    case PODIUM -> openPodium();
                    case HIGHLIGHT -> openHighlight();
                }
            }

            @Override public void onTick(long ticks) { tick(destination, ticks); }
        };
    }

    private void tick(Stage active, long ticks) {
        board.tickEdits();
        long elapsed = ticks / 20;
        switch (active) {
            case WAITING -> {
                if (api.status().drainRequested()) return;
                try {
                    board.prepare();
                } catch (RuntimeException failed) {
                    plugin.getLogger().log(java.util.logging.Level.SEVERE, "Could not prepare Build Battle plots", failed);
                    session.end(List.of());
                    return;
                }
                if (board.ready() && (!custom || hostRequested) && onlineCount() >= settings.minimum()) {
                    session.transition(phase(Stage.COUNTDOWN));
                }
            }
            case COUNTDOWN -> {
                if (onlineCount() < settings.minimum() || api.status().drainRequested()) cancelCountdown();
                else if (elapsed >= settings.countdown()) session.transition(phase(guessMode() ? Stage.GUESS : Stage.BALLOT));
            }
            case BALLOT -> {
                if (elapsed >= settings.ballot()) session.transition(phase(Stage.BUILD));
                else if (ticks % 20 == 0) bar("ballot-clock", number("seconds", settings.ballot() - elapsed));
            }
            case BUILD -> {
                if (elapsed >= settings.build() && !board.editing()) session.transition(phase(Stage.REVIEW));
                else if (ticks % 20 == 0) {
                    bar("build-clock", unparsed("theme", theme.name()), number("seconds", Math.max(0, settings.build() - elapsed)));
                    particles();
                }
            }
            case REVIEW -> {
                if (elapsed >= settings.review()) {
                    if (++visit >= tour.size()) finishRatings();
                    else session.transition(phase(Stage.REVIEW));
                } else if (ticks % 20 == 0) {
                    bar("review-clock", number("seconds", settings.review() - elapsed));
                    particles();
                }
            }
            case GUESS -> tickGuess(ticks);
            case PODIUM -> {
                if (elapsed >= settings.podium()) session.transition(phase(Stage.HIGHLIGHT));
            }
            case HIGHLIGHT -> { }
        }
    }

    private void roster() {
        var groups = new LinkedHashMap<String, List<UUID>>();
        for (var participant : session.alive()) {
            UUID id = participant.uuid();
            entrants.put(id, participant);
            session.stat(id, "games_played", 1);
            String team = settings.mode() == BuildSettings.Mode.TEAMS
                ? participant.team().map(Team::id).orElse(id.toString()) : id.toString();
            groups.computeIfAbsent(team, ignored -> new ArrayList<>()).add(id);
        }
        for (var owners : groups.values()) {
            Plot plot = board.plot(plots.size(), owners);
            plots.add(plot);
            owners.forEach(owner -> ownedPlots.put(owner, plot));
        }
    }

    private void openBallot() {
        roster();
        ballot = new ThemeDeck.Ballot(themes.choices(settings.mode(), themes != officialThemes, 3, random));
        refreshPlayers();
        broadcast("ballot-open");
    }

    private void ballotChoices(Player player) {
        for (int index = 0; index < ballot.choices().size(); index++) {
            var choice = ballot.choices().get(index);
            int option = index + 1;
            player.sendMessage(text.text(player, "ballot-option", number("number", option),
                unparsed("theme", choice.name()), unparsed("category", choice.category())).clickEvent(ClickEvent.runCommand("/buildbattle theme " + option)));
        }
    }

    int voteTheme(Player player, int option) {
        if (stage != Stage.BALLOT || !active(player.getUniqueId()) || !ballot.vote(player.getUniqueId(), option - 1)) {
            text.tell(player, "ballot-unavailable");
            return 0;
        }
        text.tell(player, "ballot-recorded", unparsed("theme", ballot.choices().get(option - 1).name()));
        return 1;
    }

    private void openBuild() {
        theme = ballot.choose(settings.voteWeight(), random);
        played(theme);
        refreshPlayers();
        broadcast("build-open", unparsed("theme", theme.name()));
        broadcast("build-tools");
    }

    private void openReview() {
        if (visit == 0) {
            var builds = new ArrayList<>(plots.stream().filter(Plot::submitted).toList());
            Collections.shuffle(builds, random);
            tour = List.copyOf(builds);
            tour.forEach(this::recordBuild);
        }
        if (tour.isEmpty()) {
            finishRatings();
            return;
        }
        viewing = tour.get(visit);
        refreshPlayers();
        broadcast("review-open", number("place", visit + 1), number("count", tour.size()));
    }

    private void recordBuild(Plot plot) {
        plot.owners.forEach(player -> session.stat(player, "builds_completed", 1));
    }

    int rate(Player player, int option) {
        if (stage != Stage.REVIEW || viewing == null || !active(player.getUniqueId())) {
            text.tell(player, "review-unavailable");
            return 0;
        }
        UUID id = player.getUniqueId();
        if (viewing.ratings.owns(id)) {
            text.tell(player, "review-own");
            return 0;
        }
        if (viewing.ratings.locked(id)) {
            text.tell(player, "review-locked");
            return 0;
        }
        var grade = Ratings.grades().get(option - 1);
        if (viewing.ratings.vote(id, grade)) {
            player.getInventory().clear();
            text.tell(player, "review-recorded", number("points", grade.points()));
            return 1;
        }
        return 0;
    }

    boolean useHotbar(Player player) {
        if (stage != Stage.REVIEW) return false;
        int slot = player.getInventory().getHeldItemSlot();
        if (slot < Ratings.grades().size() && player.getInventory().getItemInMainHand().getType() == Ratings.grades().get(slot).icon) {
            rate(player, slot + 1);
            return true;
        }
        return false;
    }

    private void finishRatings() {
        var ranked = new ArrayList<Plot>(tour);
        var scores = new HashMap<Plot, Ratings.Score>();
        for (int index = 0; index < tour.size(); index++) {
            var plot = tour.get(index);
            var score = plot.ratings.score(index);
            scores.put(plot, score);
            if (score.points() > 0) {
                plot.owners.forEach(player -> session.stat(player, "votes_received_points", score.points()));
            }
        }
        ranked.sort(Comparator.comparing(scores::get));
        finish(ranked.stream().filter(plot -> scores.get(plot).votes() > 0).limit(3)
            .map(plot -> new Result(plot.owners, plot, scores.get(plot).points())).toList());
    }

    private void openGuess() {
        roster();
        builderOrder.addAll(entrants.keySet());
        Collections.shuffle(builderOrder, random);
        if (builderOrder.size() > settings.guessRounds()) builderOrder.subList(settings.guessRounds(), builderOrder.size()).clear();
        nextRound(0);
    }

    private void nextRound(long ticks) {
        round = null;
        while (nextBuilder < builderOrder.size()) {
            UUID builder = builderOrder.get(nextBuilder++);
            if (!active(builder)) continue;
            viewing = ownedPlots.get(builder);
            var answer = themes.choices(settings.mode(), themes != officialThemes, 1, random).getFirst();
            played(answer);
            roundStarted = ticks;
            round = new GuessRound(builder, entrants.keySet(), answer, settings, random);
            refreshPlayers();
            broadcast("guess-open", unparsed("builder", entrants.get(builder).name()), unparsed("category", answer.category()));
            return;
        }
        finishGuesses();
    }

    private void tickGuess(long ticks) {
        GuessRound round = this.round;
        if (round == null) return;
        long elapsed = (ticks - roundStarted) / 20;
        if ((elapsed >= settings.guessTime() || round.complete()) && !board.editing()) {
            if (viewing.submitted()) recordBuild(viewing);
            broadcast("guess-answer", unparsed("theme", round.theme().name()));
            nextRound(ticks);
        } else if (ticks % 20 == 0) {
            for (Player player : online()) {
                UUID id = player.getUniqueId();
                player.sendActionBar(text.text(player, "guess-clock",
                    unparsed("hint", round.builder().equals(id) ? round.theme().name() : round.hint(elapsed)),
                    number("seconds", Math.max(0, settings.guessTime() - elapsed)), number("points", guessScores.getOrDefault(id, 0))));
            }
            particles();
        }
    }

    void guessChat(AsyncChatEvent event) {
        GuessRound current = round;
        if (current == null) return;
        event.setCancelled(true);
        String message = PlainTextComponentSerializer.plainText().serialize(event.message());
        Player player = event.getPlayer();
        Runnable resolve = () -> {
            if (round != current || !active(player.getUniqueId())) return;
            UUID id = player.getUniqueId();
            if (!current.canGuess(id)) return;
            int points = current.guess(id, message, (session.phaseTicks() - roundStarted) / 20);
            if (points == 0) {
                text.tell(player, "guess-miss");
                return;
            }
            guessScores.merge(id, points, Integer::sum);
            guessScores.merge(current.builder(), settings.builderPoints(), Integer::sum);
            session.stat(id, "guesses_correct", 1);
            broadcast("guess-correct", unparsed("player", player.getName()), number("points", points));
        };
        if (event.isAsynchronous()) plugin.getServer().getScheduler().runTask(plugin, resolve);
        else resolve.run();
    }

    private void finishGuesses() {
        var ranked = new ArrayList<>(entrants.keySet());
        Collections.shuffle(ranked, random);
        ranked.sort(Comparator.<UUID>comparingInt(id -> guessScores.getOrDefault(id, 0)).reversed()
            .thenComparing(Comparator.<UUID>comparingLong(id -> entrants.get(id).stat("guesses_correct")).reversed()));
        finish(ranked.stream().filter(id -> guessScores.getOrDefault(id, 0) > 0).limit(3)
            .map(id -> new Result(List.of(id), ownedPlots.get(id), guessScores.get(id))).toList());
    }

    private void finish(List<Result> placements) {
        results = placements;
        for (var result : results) result.players().forEach(player -> session.stat(player, "top3_finishes", 1));
        session.transition(phase(Stage.PODIUM));
    }

    private void openPodium() {
        viewing = null;
        refreshPlayers();
        if (results.isEmpty()) {
            broadcast("podium-empty");
            return;
        }
        for (int index = 0; index < results.size(); index++) {
            var result = results.get(index);
            int place = index + 1;
            String names = names(result.players());
            broadcast("podium-line", number("place", place), unparsed("players", names), number("points", result.points()));
            var label = board.world().spawn(board.podiumLabel(place), TextDisplay.class, display -> {
                display.text(Component.text(place + " · " + names));
                display.setBillboard(Display.Billboard.CENTER);
                display.setPersistent(false);
            });
            labels.add(label);
        }
    }

    private void openHighlight() {
        var best = results.isEmpty() ? null : results.getFirst();
        Collection<Participant> winners = best == null ? List.of() : best.players().stream().map(entrants::get).toList();
        if (best != null) {
            viewing = best.plot().submitted() ? best.plot() : null;
            if (viewing != null) {
                refreshPlayers();
                broadcast("highlight", unparsed("players", names(best.players())));
            }
            broadcast("winner", unparsed("players", names(best.players())));
            try {
                var players = winners.stream().flatMap(p -> p.player().stream()).toList();
                api.cosmetics().victory(players, Duration.ofSeconds(settings.highlight()));
            } catch (RuntimeException error) {
                plugin.getLogger().log(java.util.logging.Level.WARNING, "Build Battle victory cosmetics failed", error);
            }
        }
        session.end(winners);
    }

    private void played(ThemeDeck.Theme selected) {
        themes.played(selected);
        if (themes == officialThemes) applyHistory(history.played(selected.key()));
    }

    private void applyHistory(java.util.concurrent.CompletableFuture<List<String>> request) {
        int revision = ++historyRevision;
        Schedulers.onMain(plugin, request, (recent, failure) -> {
            if (disposed) return;
            if (failure != null) plugin.getLogger().log(java.util.logging.Level.WARNING,
                "Could not synchronize recently played Build Battle themes", failure);
            else if (revision == historyRevision) officialThemes.replaceRecent(recent);
        });
    }

    boolean guessMode() { return settings.mode() == BuildSettings.Mode.GUESS; }
    boolean owns(World world) { return board.owns(world); }

    Plot editable(Player player) {
        var plot = ownedPlots.get(player.getUniqueId());
        if (plot == null || plot.busy || !active(player.getUniqueId()) || !owns(player.getWorld())
            || !plot.bounds.view(player.getLocation(), true)) return null;
        if (stage == Stage.BUILD && session.phaseTicks() < settings.build() * 20L) return plot;
        var current = round;
        return stage == Stage.GUESS && current != null && current.builder().equals(player.getUniqueId())
            && session.phaseTicks() - roundStarted < settings.guessTime() * 20L ? plot : null;
    }

    boolean mayMove(Player player, Location to) {
        if (moving.contains(player.getUniqueId())) return true;
        Plot target = clientPlot(player);
        if (target != null) return PlotProtection.inside(board.world(), target, to, building(player));
        if (stage == Stage.PODIUM || stage == Stage.HIGHLIGHT) return board.onPodium(to);
        return !owns(to.getWorld());
    }

    boolean mayTeleport(Player player, Location from, Location to) {
        return moving.contains(player.getUniqueId()) || !owns(from.getWorld()) && !owns(to.getWorld());
    }

    private Plot clientPlot(Player player) {
        return stage == Stage.BUILD ? ownedPlots.get(player.getUniqueId()) : viewing;
    }

    private boolean building(Player player) {
        return active(player.getUniqueId()) && (stage == Stage.BUILD
            || stage == Stage.GUESS && round != null && round.builder().equals(player.getUniqueId()));
    }

    void sync(Player player) {
        if (disposed) return;
        Plot plot = clientPlot(player);
        boolean builder = plot != null && building(player);
        player.closeInventory();
        player.getInventory().clear();
        player.setGameMode(builder ? GameMode.CREATIVE : GameMode.ADVENTURE);
        player.setAllowFlight(plot != null || stage == Stage.PODIUM || stage == Stage.HIGHLIGHT);
        player.setFlying(plot != null && !builder || stage == Stage.PODIUM || stage == Stage.HIGHLIGHT);
        player.setCollidable(false);
        player.setFireTicks(0);
        player.setFallDistance(0);
        if (plot != null) {
            var spawn = plot.spawn(board.world(), !builder);
            if (builder && (spawn.getBlock().getType().isSolid() || spawn.clone().add(0, 1, 0).getBlock().getType().isSolid())) {
                spawn.setY(plot.bounds.topY() + 1);
                player.setFlying(true);
            }
            teleport(player, spawn);
            atmosphere(player, plot);
            if (builder) {
                player.getInventory().setItem(0, ItemStack.of(Material.LIGHT_BLUE_TERRACOTTA, 64));
                if (round != null) text.tell(player, "guess-secret", unparsed("theme", round.theme().name()));
            }
        } else {
            teleport(player, podiumOrLobby(player));
            player.resetPlayerTime();
            player.resetPlayerWeather();
        }
        if (stage == Stage.BALLOT && active(player.getUniqueId())) ballotChoices(player);
        if (stage == Stage.REVIEW && active(player.getUniqueId()) && !viewing.ratings.owns(player.getUniqueId())
            && !viewing.ratings.locked(player.getUniqueId())) reviewHotbar(player);
    }

    private Location podiumOrLobby(Player player) {
        if (stage == Stage.PODIUM) {
            for (int index = 0; index < results.size(); index++) {
                var team = results.get(index).players();
                int member = team.indexOf(player.getUniqueId());
                if (member >= 0) return board.podiumPlace(index + 1, team.size() == 1 ? 0 : member - .5);
            }
            return board.podiumEntry();
        }
        return stage == Stage.HIGHLIGHT ? board.podiumEntry() : lobby;
    }

    private void reviewHotbar(Player player) {
        for (var grade : Ratings.grades()) {
            var item = ItemStack.of(grade.icon);
            item.editMeta(meta -> meta.displayName(text.text(player, "ratings." + grade.id)));
            player.getInventory().setItem(grade.ordinal(), item);
        }
    }

    private void teleport(Player player, Location where) {
        UUID id = player.getUniqueId();
        moving.add(id);
        try {
            player.teleport(where, TeleportCause.PLUGIN);
        } finally {
            moving.remove(id);
        }
    }

    private void refreshPlayers() { online().forEach(this::sync); }

    void atmosphere(Plot plot) {
        online().stream().filter(player -> clientPlot(player) == plot).forEach(player -> atmosphere(player, plot));
    }

    private void atmosphere(Player player, Plot plot) {
        player.setPlayerTime(plot.time, false);
        player.setPlayerWeather(plot.weather);
    }

    private void particles() {
        for (var player : online()) {
            var plot = clientPlot(player);
            if (plot == null || plot.particles == null) continue;
            var center = plot.spawn(board.world(), false).add(0, 1, 0);
            player.spawnParticle(plot.particles, center, 8, Math.min(4, plot.bounds.size() / 4.0), 1,
                Math.min(4, plot.bounds.size() / 4.0), .01);
        }
    }

    boolean host(Player player) {
        return custom && (player.hasPermission("nexus.buildbattle.host") || api.context().ownerUuid()
            .filter(owner -> owner.equalsIgnoreCase(player.getUniqueId().toString())).isPresent());
    }

    int hostStart(Player player) {
        if (!host(player) || stage != Stage.WAITING || api.status().drainRequested()) {
            text.tell(player, "host-unavailable");
            return 0;
        }
        if (onlineCount() < settings.minimum()) {
            text.tell(player, "host-minimum", number("count", settings.minimum()));
            return 0;
        }
        hostRequested = true;
        text.tell(player, "host-requested");
        return 1;
    }

    int hostCancel(Player player) {
        if (!host(player) || stage != Stage.COUNTDOWN && !hostRequested) {
            text.tell(player, "host-unavailable");
            return 0;
        }
        cancelCountdown();
        return 1;
    }

    int hostThemes(Player player, String list) {
        if (!host(player) || stage != Stage.WAITING) {
            text.tell(player, "host-unavailable");
            return 0;
        }
        try {
            themes = list.isBlank() ? officialThemes : customDeck(list);
        } catch (IllegalArgumentException invalid) {
            text.tell(player, "host-invalid-themes");
            return 0;
        }
        text.tell(player, list.isBlank() ? "host-themes-default" : "host-themes-updated");
        return 1;
    }

    private ThemeDeck customDeck(String list) { return new ThemeDeck(ThemeDeck.custom(list), settings.recent(), List.of()); }

    private void cancelCountdown() {
        session.transition(waiting());
        broadcast("countdown-cancelled");
    }

    private long onlineCount() { return session.alive().stream().filter(participant -> active(participant.uuid())).count(); }

    private boolean active(UUID id) {
        return session.participant(id).filter(participant -> participant.state() == Participant.State.ALIVE
            && participant.player().filter(Player::isOnline).isPresent()).isPresent();
    }

    private String names(Collection<UUID> players) {
        return players.stream().map(id -> entrants.get(id).name()).collect(Collectors.joining(" & "));
    }

    private Collection<? extends Player> online() { return plugin.getServer().getOnlinePlayers(); }

    private void broadcast(String key, TagResolver... tags) { online().forEach(player -> text.tell(player, key, tags)); }

    private void bar(String key, TagResolver... tags) {
        online().forEach(player -> player.sendActionBar(text.text(player, key, tags)));
    }

    void dispose() {
        disposed = true;
        history.close();
        round = null;
        labels.forEach(Display::remove);
        if (board.world() != null) {
            for (Player player : board.world().getPlayers()) {
                player.setGameMode(GameMode.ADVENTURE);
                player.setAllowFlight(false);
                player.setCollidable(true);
                player.resetPlayerTime();
                player.resetPlayerWeather();
                teleport(player, lobby);
            }
        }
        board.dispose();
    }

    PlotBoard board() { return board; }
    BuildText text() { return text; }
    BuildSettings.PlotRules plotRules() { return settings.plot(); }
}
