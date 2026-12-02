package us.jcedeno.nexus.lobby;

import java.util.ArrayList;
import java.util.List;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.proto.v1.QueueStatus;

/** Official queues, spectator browsing and lobby instance selection. */
final class GameMenus {
    private final LobbyPlugin plugin;
    private final LobbyUi ui;

    GameMenus(LobbyPlugin plugin) {
        this.plugin = plugin;
        ui = plugin.ui;
    }

    void home(Player player) {
        ui.open(player, ui.screen(player, "games", null, screen -> {
            int index = 0;
            for (LobbyUi.Game game : ui.games().stream().limit(LobbyUi.GRID.size()).toList()) {
                var counts = counts(game);
                int slot = LobbyUi.GRID.get(index);
                List<Component> lore = new ArrayList<>(badges(player, game));
                lore.add(ui.text(player, "game.counts", "queued", number(counts.queued()), "playing", number(counts.playing())));
                lore.add(ui.text(player, "game.modes"));
                screen.tile("game-" + game.id(), slot, game.icon(), ui.text(player, "game.name", "game", game.name()),
                    lore, () -> modes(player, game, 0));
                index++;
            }
            screen.action("tournaments", 46, Material.GOLDEN_SWORD, "cup.tournaments", () -> plugin.tournaments.open(player));
            screen.action("spectate", 48, Material.ENDER_EYE, "game.spectate",
                () -> plugin.directory.open(player, DirectoryQuery.Scope.SPECTATE, () -> home(player)));
            screen.action("host", 50, Material.CRAFTING_TABLE, "game.host",
                () -> plugin.forms.templates(player, true, () -> home(player)));
        }));
    }

    void modes(Player player, String gameId) {
        ui.games().stream().filter(game -> game.id().equals(gameId)).findFirst()
            .ifPresent(game -> modes(player, game, 0));
    }

    private void modes(Player player, LobbyUi.Game game, int page) {
        ui.open(player, ui.screen(player, "modes", () -> home(player), screen -> {
            if (plugin.store.priority(player)) screen.tile("priority", 4, Material.GOLD_NUGGET,
                ui.text(player, plugin.store.priorityKey()), List.of(), null);
            List<String> modes = plugin.network.modes(game).stream()
                .sorted(java.util.Comparator.comparing(mode -> !plugin.tournaments.features(game.id(), mode))).toList();
            List<String> entries = DirectoryQuery.slice(modes, page, LobbyUi.GRID.size());
            for (int i = 0; i < entries.size(); i++) {
                String mode = entries.get(i);
                QueueStatus status = plugin.network.queue(game.id(), mode);
                int slot = entries.size() <= 5 ? 20 + i : LobbyUi.GRID.get(i);
                screen.tile("mode-" + mode, slot, game.icon(), ui.text(player, "game.mode",
                    "game", game.name(), "mode", LobbyUi.label(mode)),
                    List.of(ui.text(player, game.rankedModes().contains(mode) || mode.endsWith("-ranked") || mode.equals("ranked") ? "game.ranked" : "game.casual"),
                        ui.text(player, "game.counts", "queued", number(status.getPlayersQueued()),
                            "playing", number(status.getPlayersInGame())),
                        ui.text(player, "game.open", "open", number(status.getOpenServers())), ui.text(player, "game.enqueue")),
                    () -> plugin.players.enqueue(player, game.id(), mode));
            }
            if (entries.isEmpty()) screen.notice(Material.BARRIER, "game.no-modes");
            if (page > 0 || modes.size() > LobbyUi.GRID.size()) screen.pager(page + 1,
                page > 0 ? () -> modes(player, game, page - 1) : null,
                (page + 1) * LobbyUi.GRID.size() < modes.size() ? () -> modes(player, game, page + 1) : null);
        }));
    }

    void lobbies(Player player, int page) {
        ui.open(player, ui.screen(player, "lobbies", null, screen -> {
            var lobbies = plugin.network.lobbies();
            var entries = DirectoryQuery.slice(lobbies, page, LobbyUi.GRID.size());
            String current = plugin.api.context().serverId();
            for (int i = 0; i < entries.size(); i++) {
                var entry = entries.get(i);
                boolean here = entry.getServerId().equals(current);
                int online = entry.getHeartbeat().getPlayersCount();
                int capacity = entry.getHeartbeat().getMaxPlayers();
                boolean full = capacity > 0 && online >= capacity;
                screen.put(LobbyUi.GRID.get(i), "lobby", here ? Material.LIME_DYE : Material.END_CRYSTAL,
                    ui.text(player, "lobbies.name", "server", entry.getServerId()), List.of(
                        ui.text(player, "server.population", "online", number(online), "max", number(capacity)),
                        ui.text(player, here ? "lobbies.current" : full ? "lobbies.full" : "lobbies.switch")),
                    here || full ? null : () -> {
                        plugin.transfers.cancel(player, false);
                        plugin.transfers.connect(player, entry.getServerId());
                    });
            }
            if (entries.isEmpty()) screen.notice(Material.CLOCK, "lobbies.empty");
            screen.pager(page + 1, page > 0 ? () -> lobbies(player, page - 1) : null,
                (page + 1) * LobbyUi.GRID.size() < lobbies.size() ? () -> lobbies(player, page + 1) : null);
        }));
    }

    record Counts(int playing, int queued) {}

    Counts counts(LobbyUi.Game game) {
        int playing = 0;
        int queued = 0;
        for (String mode : plugin.network.modes(game)) {
            QueueStatus status = plugin.network.queue(game.id(), mode);
            playing += status.getPlayersInGame();
            queued += status.getPlayersQueued();
        }
        return new Counts(playing, queued);
    }

    List<Component> badges(Audience audience, LobbyUi.Game game) {
        List<Component> badges = new ArrayList<>();
        if (game.featured() || plugin.tournaments.features(game.id(), "")) badges.add(ui.text(audience, "game.featured"));
        if (game.fresh()) badges.add(ui.text(audience, "game.new"));
        if (!game.mutator().isBlank()) badges.add(ui.text(audience, "game.mutator", "mutator", game.mutator()));
        return badges;
    }

    private static String number(int value) { return Integer.toString(value); }
}
