package us.jcedeno.nexus.lobby;

import static us.jcedeno.nexus.proto.v1.TournamentMatchStatus.*;
import static us.jcedeno.nexus.proto.v1.TournamentStatus.*;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.client.tournaments.TournamentClient;
import us.jcedeno.nexus.proto.v1.*;

/** Lobby tournament navigation and the active event's shared progress display. */
final class TournamentMenus implements AutoCloseable {
    private final LobbyPlugin plugin;
    private final LobbyUi ui;
    private final TournamentClient client;
    private final BossBar banner = BossBar.bossBar(Component.empty(), 1f, BossBar.Color.GREEN, BossBar.Overlay.PROGRESS);
    private List<SeasonalEvent> events = List.of();
    private long nextPoll;
    private boolean polling;

    TournamentMenus(LobbyPlugin plugin, ControlPlaneAccess access) {
        this.plugin = plugin;
        ui = plugin.ui;
        client = access == null ? null : new TournamentClient(access.url(), access.token());
    }

    void open(Player player) { list(player, List.of("")); }

    private void list(Player player, List<String> tokens) {
        if (!available(player)) return;
        ui.load(player, "tournaments", () -> plugin.games.home(player), () -> client.list(tokens.getLast()), (screen, result) -> {
            int index = 0;
            for (var cup : result.getTournamentsList()) {
                var rules = cup.getRules();
                screen.tile(cup.getId(), LobbyUi.GRID.get(index++), ui.gameIcon(rules.getGame(), Material.GOLD_INGOT),
                    ui.text(player, "cup.name", "name", rules.getName()),
                    List.of(ui.text(player, "cup.game", "game", ui.gameName(rules.getGame()), "mode", LobbyUi.label(rules.getMode())),
                        ui.text(player, "cup.starts", "date", date(rules.getStartsAt())),
                        ui.text(player, "cup.status." + status(cup))), () -> detail(player, cup.getId(), 0, tokens));
            }
            if (index == 0) screen.notice(Material.BARRIER, "cup.none");
            if (tokens.size() > 1 || !result.getNextPageToken().isEmpty()) {
                var next = new java.util.ArrayList<>(tokens);
                next.add(result.getNextPageToken());
                screen.pager(tokens.size(), tokens.size() == 1 ? null : () -> list(player, tokens.subList(0, tokens.size()-1)),
                    result.getNextPageToken().isEmpty() ? null : () -> list(player, next));
            }
            screen.action("events", 50, Material.CLOCK, "cup.events", () -> calendar(player, 0));
        });
    }

    private void calendar(Player player, int page) {
        if (!available(player)) return;
        ui.load(player, "season-events", () -> open(player), client::events, (screen, entries) -> {
            var sorted = entries.stream().sorted(Comparator.comparingLong(event -> event.getRules().getStartsAt().getSeconds())).toList();
            int index = 0;
            for (var event : DirectoryQuery.slice(sorted, page, LobbyUi.GRID.size())) {
                var rules = event.getRules();
                screen.tile(rules.getId(), LobbyUi.GRID.get(index++), Material.CLOCK, ui.text(player, "cup.name", "name", rules.getName()),
                    List.of(ui.text(player, "cup.event-description", "description", rules.getDescription()),
                        ui.text(player, "cup.window", "from", date(rules.getStartsAt()), "until", date(rules.getEndsAt()))),
                    event.getActive() && !rules.getFeaturedGame().isEmpty()
                        ? () -> plugin.players.enqueue(player, rules.getFeaturedGame(), rules.getFeaturedMode()) : null);
            }
            if (index == 0) screen.notice(Material.BARRIER, "cup.no-events");
            if (page > 0 || sorted.size() > LobbyUi.GRID.size()) screen.pager(page+1,
                page == 0 ? null : () -> calendar(player, page-1),
                (page+1)*LobbyUi.GRID.size() >= sorted.size() ? null : () -> calendar(player, page+1));
        });
    }

    private void detail(Player player, String id, int page, List<String> tokens) {
        ui.load(player, "tournament-bracket", () -> list(player, tokens), () -> client.get(id), (screen, cup) -> {
            var rules = cup.getRules();
            String playerId = player.getUniqueId().toString();
            var ownEntry = cup.getEntriesList().stream().filter(entry -> entry.getPlayersList().stream()
                .anyMatch(p -> p.getUuid().equals(playerId))).findFirst();
            Runnable reload = () -> detail(player, id, page, tokens);
            screen.tile("summary", 4, Material.NETHER_STAR, ui.text(player, "cup.name", "name", rules.getName()),
                List.of(ui.text(player, "cup.status." + status(cup)),
                    ui.text(player, "cup.entries", "count", Integer.toString(cup.getEntriesCount()), "max", Integer.toString(rules.getMaxEntries())),
                    ui.text(player, "cup.winner", "winner", team(player, cup, cup.getWinnerEntryId()))), null);
            if (cup.getStatus() == TOURNAMENT_STATUS_SIGN_UP && ownEntry.isEmpty()) {
                screen.action("enter", 49, Material.WRITABLE_BOOK, rules.getTeamSize() == 1 ? "cup.enter" : "cup.enter-party",
                    () -> plugin.receive(player, client.enter(player.getUniqueId(), id, rules.getTeamSize() > 1),
                        ignored -> reload.run(), error -> plugin.error(player, error)));
            }
            if (cup.getStatus() == TOURNAMENT_STATUS_CHECK_IN && ownEntry.filter(entry -> entry.getId().equals(playerId) && !entry.getCheckedIn()).isPresent()) {
                screen.action("check-in", 49, Material.LIME_DYE, "cup.check-in",
                    () -> plugin.receive(player, client.checkIn(player.getUniqueId(), id), ignored -> reload.run(), error -> plugin.error(player, error)));
            }
            screen.action("refresh", 53, Material.CLOCK, "cup.refresh", reload);
            int index = 0;
            var matches = cup.getMatchesList();
            for (var match : DirectoryQuery.slice(matches, page, LobbyUi.GRID.size())) {
                boolean member = ownEntry.filter(entry -> entry.getId().equals(match.getFirstEntryId()) ||
                    entry.getId().equals(match.getSecondEntryId())).isPresent();
                Runnable action = null;
                String statusKey = match.getStatus().name().replace("TOURNAMENT_MATCH_STATUS_", "").toLowerCase(java.util.Locale.ROOT);
                if (match.getStatus() == TOURNAMENT_MATCH_STATUS_READY && (member || rules.getFeatured())) {
                    statusKey = member ? "join" : "spectate";
                    action = () -> join(player, id, match.getId(), !member);
                } else if (match.getStatus() == TOURNAMENT_MATCH_STATUS_COMPLETE && member && match.hasReviewUntil() && Instant.now().isBefore(instant(match.getReviewUntil()))) {
                    action = () -> ui.textDialog(player, "cup.dispute", "", 300,
                        reason -> plugin.receive(player, client.dispute(player.getUniqueId(), id, match.getId(), reason),
                            ignored -> reload.run(), error -> plugin.error(player, error)), reload);
                }
                screen.tile("match-" + match.getId(), LobbyUi.GRID.get(index++), Material.IRON_SWORD,
                    ui.text(player, "cup.pair", "first", team(player, cup, match.getFirstEntryId()),
                        "second", team(player, cup, match.getSecondEntryId())),
                    List.of(ui.text(player, "cup.round", "round", Integer.toString(match.getRound()), "bracket", LobbyUi.label(match.getBracket())),
                        ui.text(player, "cup.score", "first", Integer.toString(match.getFirstWins()), "second", Integer.toString(match.getSecondWins())),
                        ui.text(player, "cup.match." + statusKey)), action);
            }
            if (matches.isEmpty()) screen.notice(Material.PAPER, "cup.no-matches");
            if (page > 0 || matches.size() > LobbyUi.GRID.size()) screen.pager(page+1,
                page == 0 ? null : () -> detail(player, id, page-1, tokens),
                (page+1)*LobbyUi.GRID.size() >= matches.size() ? null : () -> detail(player, id, page+1, tokens));
        });
    }

    void join(Player player, String cup, String match, boolean spectator) {
        if (!available(player)) return;
        plugin.receive(player, client.join(player.getUniqueId(), cup, match, spectator),
            ignored -> player.closeInventory(), error -> plugin.error(player, error));
    }

    boolean features(String game, String mode) {
        return events.stream().anyMatch(event -> event.getActive() && event.getRules().getFeaturedGame().equals(game) &&
            (mode.isEmpty() || event.getRules().getFeaturedMode().equals(mode)));
    }

    void pollSoon() { nextPoll = 0; }

    void tick(long now) {
        if (client == null) return;
        if (!polling && now >= nextPoll) {
            nextPoll = now + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            polling = true;
            client.events().whenComplete((value, error) -> plugin.main(() -> {
                polling = false;
                if (error == null) events = value;
            }));
        }
        var active = events.stream().filter(SeasonalEvent::getActive)
            .filter(event -> Instant.now().isBefore(instant(event.getRules().getEndsAt())))
            .sorted(Comparator.comparing(event -> event.getRules().getId())).toList();
        var featured = active.isEmpty() ? null : active.getFirst();
        plugin.displays.eventTheme(active.stream().map(event -> event.getRules().getLobbyTheme())
            .filter(theme -> !theme.isEmpty()).findFirst().orElse(""));
        if (featured == null) {
            plugin.getServer().getOnlinePlayers().forEach(p -> p.hideBossBar(banner));
            return;
        }
        var rules = featured.getRules();
        long goal = rules.getCommunityGoal();
        banner.progress(goal <= 0 ? 1f : Math.clamp((float) featured.getProgress() / goal, 0f, 1f));
        banner.color(switch (rules.getLobbyTheme()) {
            case "winter" -> BossBar.Color.BLUE;
            case "harvest" -> BossBar.Color.YELLOW;
            case "twilight" -> BossBar.Color.PURPLE;
            default -> BossBar.Color.GREEN;
        });
        banner.name(goal > 0
            ? ui.text(plugin.getServer().getConsoleSender(), "cup.banner-goal", "name", rules.getName(),
                "current", Long.toString(featured.getProgress()), "goal", Long.toString(goal))
            : ui.text(plugin.getServer().getConsoleSender(), "cup.name", "name", rules.getName()));
        plugin.getServer().getOnlinePlayers().forEach(p -> p.showBossBar(banner));
    }

    private String team(Player player, Tournament cup, String id) {
        if (id.isEmpty()) return ui.plain(player, "cup.empty-seat");
        return cup.getEntriesList().stream().filter(e -> e.getId().equals(id)).findFirst()
            .map(entry -> String.join(" + ", entry.getPlayersList().stream()
                .map(p -> p.getName().isEmpty() ? p.getUuid().substring(0, 8) : p.getName()).toList())).orElse(id);
    }

    private static String status(Tournament cup) {
        return cup.getStatus().name().replace("TOURNAMENT_STATUS_", "").toLowerCase(java.util.Locale.ROOT);
    }

    private static Instant instant(com.google.protobuf.Timestamp stamp) {
        return Instant.ofEpochSecond(stamp.getSeconds(), stamp.getNanos());
    }

    private static String date(com.google.protobuf.Timestamp stamp) {
        return DateTimeFormatter.ISO_INSTANT.format(instant(stamp));
    }

    private boolean available(Player player) {
        if (client != null) return true;
        failed(player);
        return false;
    }

    private void failed(Player player) { ui.say(player, "cup.unavailable"); }

    @Override public void close() {
        plugin.getServer().getOnlinePlayers().forEach(p -> p.hideBossBar(banner));
        if (client != null) client.close();
    }
}
