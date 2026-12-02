package us.jcedeno.nexus.lobby;

import static us.jcedeno.nexus.proto.v1.ProgressionMetric.PROGRESSION_METRIC_STAT;
import static us.jcedeno.nexus.proto.v1.ProgressionPeriod.PROGRESSION_PERIOD_ALL_TIME;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.EquipmentSlot;
import us.jcedeno.nexus.proto.v1.GetProgressionLeaderboardRequest;
import us.jcedeno.nexus.proto.v1.ProgressionLeaderboardEntry;
import us.jcedeno.nexus.proto.v1.ProgressionPeriod;

/** Shared world displays with bounded update work independent of the number of viewers. */
final class LobbyDisplays implements Listener {
    private final LobbyPlugin plugin;
    private final Map<UUID, Consumer<Player>> actions = new HashMap<>();
    private final Map<UUID, Long> lastInteractions = new HashMap<>();
    private final List<Selector> selectors = new ArrayList<>();
    private final List<Board> boards = new ArrayList<>();
    private final List<Decoration> decorations = new ArrayList<>();
    private TextColor accent;
    private String calendarTheme = "";
    private long nextTick;
    private int rotation;

    private static final class Selector {
        final ConfigurationSection config;
        final LobbyUi.Game game;
        final String feature;
        Entity actor;
        TextDisplay title;
        GameMenus.Counts counts;

        Selector(ConfigurationSection config, LobbyUi.Game game, String feature) {
            this.config = config;
            this.game = game;
            this.feature = feature;
        }
    }

    private static final class Board {
        final ConfigurationSection config;
        final List<GetProgressionLeaderboardRequest> pages;
        TextDisplay display;
        GetProgressionLeaderboardRequest visible;
        java.util.concurrent.CompletableFuture<?> pending;
        Component rendered;

        Board(ConfigurationSection config, List<GetProgressionLeaderboardRequest> pages) {
            this.config = config;
            this.pages = pages;
        }
    }

    private static final class Decoration {
        final ConfigurationSection config;
        final Material material;
        BlockDisplay display;

        Decoration(ConfigurationSection config, Material material) {
            this.config = config;
            this.material = material;
        }
    }

    LobbyDisplays(LobbyPlugin plugin) {
        this.plugin = plugin;
        reload();
    }

    void reload() {
        reset();
        var config = plugin.getConfig();
        for (ConfigurationSection section : sections(config.getConfigurationSection("npcs"))) {
            String gameId = section.getString("game", "");
            String feature = section.getString("feature", "");
            var game = plugin.ui.games().stream().filter(entry -> entry.id().equals(gameId)).findFirst().orElse(null);
            if (game != null || List.of("store", "rewards", "wardrobe", "parkour").contains(feature))
                selectors.add(new Selector(section, game, feature));
        }
        for (ConfigurationSection section : sections(config.getConfigurationSection("leaderboards"))) {
            var entries = sections(section.getConfigurationSection("rotation"));
            var requests = (entries.isEmpty() ? List.of(section) : entries).stream().map(LobbyDisplays::request).toList();
            boards.add(new Board(section, requests));
        }
        loadTheme();
        rotation = Math.max(5, config.getInt("refresh.leaderboard-rotation-seconds", 15));
    }

    void eventTheme(String theme) {
        if (calendarTheme.equals(theme)) return;
        calendarTheme = theme;
        loadTheme();
    }

    private void loadTheme() {
        for (Decoration decoration : decorations) if (decoration.display != null) decoration.display.remove();
        decorations.clear();
        accent = null;
        var config = plugin.getConfig();
        String active = calendarTheme.isEmpty() ? config.getString("season.active", "") : calendarTheme;
        if (active.isBlank()) return;
        var theme = config.getConfigurationSection("season.themes." + active);
        if (theme == null) return;
        accent = TextColor.fromHexString(theme.getString("accent", ""));
        for (var section : sections(theme.getConfigurationSection("decorations"))) {
            String block = section.getString("block", "");
            Material material = block.isBlank() ? null : Material.matchMaterial(block);
            if (material != null && material.isBlock() && !material.isAir()) decorations.add(new Decoration(section, material));
        }
    }

    void tick() {
        long now = System.nanoTime();
        if (now < nextTick) return;
        nextTick = now + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        Audience audience = Bukkit.getConsoleSender();
        for (Selector selector : selectors) drawSelector(audience, selector);
        for (Board board : boards) drawBoard(audience, board);
        for (Decoration decoration : decorations) {
            if (decoration.display != null && decoration.display.isValid()) continue;
            Location position = renderLocation(decoration.config);
            if (position != null) decoration.display = position.getWorld().spawn(position, BlockDisplay.class, display -> {
                display.setBlock(decoration.material.createBlockData());
                configure(display);
            });
        }
        lastInteractions.values().removeIf(tick -> Bukkit.getCurrentTick() - tick > 20);
    }

    private void drawSelector(Audience audience, Selector selector) {
        if (selector.actor == null || !selector.actor.isValid() || !selector.title.isValid()) {
            remove(selector);
            Location at = renderLocation(selector.config);
            if (at == null) return;
            selector.actor = spawn(at, selector.config.getString("entity", "mannequin").equalsIgnoreCase("armor-stand"));
            selector.title = text(at.clone().add(0, 2.2, 0));
            Consumer<Player> click = selector.game != null ? player -> plugin.games.modes(player, selector.game.id())
                : switch (selector.feature) {
                    case "store" -> plugin.store::home;
                    case "rewards" -> plugin.rewards::open;
                    case "wardrobe" -> plugin::wardrobe;
                    case "parkour" -> plugin.parkour::start;
                    default -> throw new IllegalStateException("Unknown selector " + selector.feature);
                };
            actions.put(selector.actor.getUniqueId(), click);
            selector.counts = null;
            if (selector.game == null) selector.title.text(themed(plugin.ui.text(audience, "world." + selector.feature)));
        }
        if (selector.game == null) return;
        var counts = plugin.games.counts(selector.game);
        if (counts.equals(selector.counts)) return;
        selector.counts = counts;
        Component copy = plugin.ui.text(audience, "world.selector", "game", selector.game.name(),
            "playing", Integer.toString(counts.playing()), "queued", Integer.toString(counts.queued()));
        for (Component badge : plugin.games.badges(audience, selector.game)) copy = copy.append(Component.newline()).append(badge);
        selector.title.text(themed(copy));
    }

    private void drawBoard(Audience audience, Board board) {
        if (board.display == null || !board.display.isValid()) {
            Location at = renderLocation(board.config);
            if (at == null) return;
            board.display = text(at);
            board.rendered = null;
        }
        int index = Math.floorMod(Math.floorDiv(java.time.Instant.now().getEpochSecond(), rotation), board.pages.size());
        var request = board.pages.get(index);
        var response = plugin.progression.leaderboard(request);
        if (request.equals(board.visible) && response == board.pending && board.rendered != null) return;
        boolean rotated = !request.equals(board.visible);
        board.visible = request;
        board.pending = response;
        if (rotated || board.rendered == null)
            show(board, ranking(audience, request).append(Component.newline()).append(plugin.ui.text(audience, "nav.loading")));
        response.whenComplete((result, error) -> plugin.main(() -> {
            if (board.pending != response || !request.equals(board.visible) || board.display == null || !board.display.isValid()) return;
            Component heading = ranking(audience, request);
            String empty = error == null ? "stats.leaderboard-empty" : "error.unavailable";
            show(board, renderRanking(heading, error == null ? result.getEntriesList() : List.of(),
                plugin.ui.text(audience, empty), entry -> plugin.ui.text(audience, "stats.rank",
                    "rank", Long.toString(entry.getRank()), "player", entry.getPlayer().getName().isBlank()
                        ? plugin.identity.display(entry.getPlayer().getUuid(), "?") : entry.getPlayer().getName(),
                    "value", parkourBoard(request) ? LobbyParkour.format(entry.getValue()) + " s" : Long.toString(entry.getValue()))));
        }));
    }

    static Component renderRanking(Component heading, List<ProgressionLeaderboardEntry> entries, Component empty,
                                   java.util.function.Function<ProgressionLeaderboardEntry, Component> row) {
        if (entries.isEmpty()) return heading.append(Component.newline()).append(empty);
        for (var entry : entries) heading = heading.append(Component.newline()).append(row.apply(entry));
        return heading;
    }

    private Component ranking(Audience audience, GetProgressionLeaderboardRequest request) {
        if (parkourBoard(request)) {
            return plugin.ui.text(audience, "progress.parkour-ranking", "course", LobbyUi.label(request.getMode()),
                "period", plugin.progression.period(audience, request.getPeriod()));
        }
        return plugin.ui.text(audience, "progress.ranking", "game", plugin.ui.gameName(request.getGameType()),
            "stat", LobbyUi.label(request.getStatKey()), "period", plugin.progression.period(audience, request.getPeriod()));
    }

    private static boolean parkourBoard(GetProgressionLeaderboardRequest request) {
        return request.getGameType().equals("parkour") && request.getStatKey().equals("best_time_ms");
    }

    private void show(Board board, Component copy) {
        Component text = themed(copy);
        if (!text.equals(board.rendered)) {
            board.rendered = text;
            board.display.text(text);
        }
    }

    static GetProgressionLeaderboardRequest request(ConfigurationSection section) {
        String value = section.getString("period", "all_time").replace('-', '_').toUpperCase(Locale.ROOT);
        ProgressionPeriod period;
        try {
            period = ProgressionPeriod.valueOf("PROGRESSION_PERIOD_" + value);
        } catch (IllegalArgumentException ignored) {
            period = PROGRESSION_PERIOD_ALL_TIME;
        }
        return GetProgressionLeaderboardRequest.newBuilder().setMetric(PROGRESSION_METRIC_STAT).setPeriod(period)
            .setGameType(section.getString("game", "uhc")).setStatKey(section.getString("stat", "wins"))
            .setMode(section.getString("mode", ""))
            .setLimit(Math.clamp(section.getInt("entries", 5), 1, 10)).build();
    }

    private static List<ConfigurationSection> sections(ConfigurationSection parent) {
        return parent == null ? List.of() : parent.getKeys(false).stream().filter(parent::isConfigurationSection)
            .map(parent::getConfigurationSection).toList();
    }

    private Component themed(Component copy) {
        return accent == null ? copy : Component.empty().color(accent).append(copy);
    }

    TextColor accent() { return accent; }

    void reset() {
        selectors.forEach(this::remove);
        for (Board board : boards) {
            if (board.display != null) board.display.remove();
            board.pending = null;
        }
        for (Decoration decoration : decorations) if (decoration.display != null) decoration.display.remove();
        selectors.clear();
        boards.clear();
        decorations.clear();
        actions.clear();
        lastInteractions.clear();
        nextTick = 0;
        accent = null;
    }

    private Location renderLocation(ConfigurationSection section) {
        Location at = plugin.world.location(section);
        if (at == null || !at.getWorld().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) return null;
        if (section.getBoolean("snap-to-ground", false))
            at.setY(at.getWorld().getHighestBlockYAt(at) + 1 + section.getDouble("height", 0));
        return at;
    }

    private static Entity spawn(Location at, boolean armorStand) {
        if (!armorStand) {
            try {
                return at.getWorld().spawn(at, Mannequin.class, mannequin -> {
                    mannequin.setImmovable(true);
                    mannequin.setGravity(false);
                    mannequin.setInvulnerable(true);
                    mannequin.setCollidable(false);
                    mannequin.setPersistent(false);
                    mannequin.setDescription(Component.empty());
                });
            } catch (IllegalArgumentException | UnsupportedOperationException | LinkageError ignored) {
                // Older implementations may expose the API without a mannequin factory.
            }
        }
        return at.getWorld().spawn(at, ArmorStand.class, stand -> {
            stand.setGravity(false);
            stand.setInvulnerable(true);
            stand.setArms(true);
            stand.setCollidable(false);
            stand.setPersistent(false);
        });
    }

    private static TextDisplay text(Location at) {
        return at.getWorld().spawn(at, TextDisplay.class, display -> {
            configure(display);
            display.setBillboard(Display.Billboard.CENTER);
            display.setShadowed(true);
            display.setLineWidth(220);
        });
    }

    private static void configure(Display display) {
        display.setPersistent(false);
        display.setInvulnerable(true);
    }

    private void remove(Selector selector) {
        if (selector.actor != null) {
            actions.remove(selector.actor.getUniqueId());
            selector.actor.remove();
        }
        if (selector.title != null) selector.title.remove();
        selector.actor = null;
        selector.title = null;
    }

    @EventHandler void click(PlayerInteractEntityEvent event) { interact(event); }
    @EventHandler void clickAt(PlayerInteractAtEntityEvent event) { interact(event); }

    private void interact(PlayerInteractEntityEvent event) {
        var action = actions.get(event.getRightClicked().getUniqueId());
        if (action == null) return;
        event.setCancelled(true);
        if (event.getHand() != EquipmentSlot.HAND) return;
        long tick = Bukkit.getCurrentTick();
        Long last = lastInteractions.put(event.getPlayer().getUniqueId(), tick);
        if (last != null && tick - last < 4) return;
        plugin.ui.sound(event.getPlayer(), "open");
        action.accept(event.getPlayer());
    }
}
