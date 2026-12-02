package us.jcedeno.nexus.lobby;

import static us.jcedeno.nexus.proto.v1.GameState.GAME_STATE_IN_GAME;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.core.gui.MenuView;
import us.jcedeno.nexus.core.plan.PlanPause;
import us.jcedeno.nexus.proto.v1.*;

/** Live request-backed public, personal and spectator server directories. */
final class ServerDirectoryMenus {
    private final LobbyPlugin plugin;
    private final LobbyUi ui;

    ServerDirectoryMenus(LobbyPlugin plugin) {
        this.plugin = plugin;
        ui = plugin.ui;
    }

    void open(Player player, DirectoryQuery.Scope scope, Runnable back) {
        ui.open(player, new Directory(player, scope, back));
    }

    private final class Directory extends LobbyUi.Screen {
        private final DirectoryQuery.Scope scope;
        private final DirectoryQuery query;
        private final String viewer;
        private ListServersResponse page;
        private long requestSerial;
        private long nextPoll;
        private boolean loading;
        private boolean error;
        private int requestedNetworkRevision = -1;

        Directory(Player player, DirectoryQuery.Scope scope, Runnable back) {
            ui.super(player, switch (scope) {
                case PUBLIC -> "browser";
                case PERSONAL -> "personal";
                case SPECTATE -> "spectate";
            }, back);
            this.scope = scope;
            this.query = new DirectoryQuery(scope);
            this.viewer = LobbyPlayers.id(player);
        }

        @Override void content(MenuView view) {
            if (!loading && !error && (System.nanoTime() >= nextPoll
                || requestedNetworkRevision != plugin.network.directoryRevision())) fetch();
            if (scope != DirectoryQuery.Scope.PERSONAL) filters();
            Set<String> matches = scope == DirectoryQuery.Scope.SPECTATE ? plugin.network.runningMatches() : Set.of();
            List<Server> entries = page == null ? List.of() : visible(page, matches);
            if (error) action("retry", 22, Material.REDSTONE, "nav.retry", this::navigate);
            else if (page == null) notice(Material.CLOCK, "nav.loading");
            else if (entries.isEmpty()) notice(Material.MAP, "server.empty");
            else {
                for (int i = 0; i < entries.size(); i++) {
                    Server server = plugin.network.present(entries.get(i));
                    if (scope == DirectoryQuery.Scope.SPECTATE && server.getGameState() != GAME_STATE_IN_GAME) continue;
                    put(LobbyUi.GRID.get(i), iconId(server), serverIcon(server), serverTitle(player, server),
                        lore(player, server, scope == DirectoryQuery.Scope.PERSONAL), () -> select(server));
                }
            }
            Runnable next = page != null && !page.getNextPageToken().isEmpty() && !error ? () -> {
                if (query.next(page.getNextPageToken())) navigate();
            } : null;
            pager(query.pageNumber(), query.pageNumber() > 1 ? () -> {
                if (query.previous()) navigate();
            } : null, next);
        }

        private void filters() {
            if (scope == DirectoryQuery.Scope.PUBLIC) action("invite", 53, Material.TRIPWIRE_HOOK, "browser.invite.action",
                () -> ui.textDialog(player, "browser.invite.input", "", 63, this::invite, () -> ui.open(player, this)));
            String sort = switch (query.sort()) {
                case PLAYERS -> "players";
                case NAME -> "name";
                case NEWEST -> "newest";
            };
            action("sort", 46, Material.COMPARATOR, "browser.sort", () -> {
                query.sortNext();
                navigate();
            }, "sort", ui.plain(player, "browser.order." + sort));
            String game = query.game().isBlank() ? ui.plain(player, "browser.all") : ui.gameName(query.game());
            action("filter", 51, Material.HOPPER, "browser.filter", this::filter, "game", game);
            action("search", 52, Material.SPYGLASS, "browser.search", () -> ui.textDialog(player, "browser.query",
                query.search(), 64, value -> {
                    query.search(value);
                    navigate();
                    ui.open(player, this);
                }, () -> ui.open(player, this)), "search",
                query.search().isBlank() ? ui.plain(player, "browser.all") : query.search());
        }

        private void invite(String value) {
            String id = value.strip().toLowerCase(Locale.ROOT);
            if (!id.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) {
                ui.say(player, "browser.invite.invalid");
                ui.open(player, this);
                return;
            }
            LobbyUi.Screen lookup = ui.screen(player, "browser", () -> ui.open(player, this),
                screen -> screen.notice(Material.CLOCK, "nav.loading"));
            ui.open(player, lookup);
            plugin.receive(player, plugin.backend.rpc().getServer(id), server -> {
                if (!lookup.active()) return;
                if (ServerAccess.acceptsGuests(server) && (server.getKind() == ServerKind.SERVER_KIND_PERSISTENT
                    || server.getKind() == ServerKind.SERVER_KIND_CUSTOM_GAME
                    || server.getTagsList().contains("official-realm"))) {
                    ui.open(player, this);
                    plugin.transfers.join(player, server, () -> ui.open(player, this));
                } else {
                    ui.say(player, "browser.invite.invalid");
                    ui.open(player, this);
                }
            }, failure -> {
                if (!lookup.active()) return;
                if (LobbyPlugin.cause(failure) instanceof NexusRpcException rpc && rpc.code().equals("not_found")) {
                    ui.say(player, "browser.invite.invalid");
                } else {
                    plugin.error(player, failure);
                }
                ui.open(player, this);
            });
        }

        private void filter() {
            List<String> games = new ArrayList<>(List.of("all"));
            if (scope == DirectoryQuery.Scope.PUBLIC) games.add("survival");
            ui.games().stream().map(LobbyUi.Game::id).filter(game -> !games.contains(game)).toList().forEach(games::add);
            ui.dialog(player, ui.text(player, "browser.filter"), List.of(), List.of(ui.choice("game",
                ui.text(player, "browser.filter"), games, query.game(), id -> id.equals("all")
                    ? ui.text(player, "browser.all") : Component.text(ui.gameName(id)))), response -> {
                String selected = response.getText("game");
                if (games.contains(selected)) {
                    query.game(selected.equals("all") ? "" : selected);
                    navigate();
                }
                ui.open(player, this);
            }, () -> ui.open(player, this));
        }

        private void select(Server server) {
            if (scope == DirectoryQuery.Scope.PERSONAL) {
                plugin.management.open(player, server.getId(), () -> ui.open(player, this));
            } else if (scope == DirectoryQuery.Scope.SPECTATE) {
                plugin.receive(player, plugin.backend.rpc().getServer(server.getId()), fresh -> {
                    if (!active()) return;
                    fresh = plugin.network.present(fresh);
                    if (fresh.getGameState() == GAME_STATE_IN_GAME && fresh.getPhase() == ServerPhase.SERVER_PHASE_READY) {
                        plugin.transfers.join(player, fresh, () -> ui.open(player, this));
                    } else {
                        ui.say(player, "game.spectate-ended");
                        navigate();
                    }
                }, failure -> plugin.error(player, failure));
            } else {
                plugin.transfers.join(player, server, () -> ui.open(player, this));
            }
        }

        private void navigate() {
            page = null;
            error = false;
            fetch();
            refresh();
        }

        private void fetch() {
            long serial = ++requestSerial;
            loading = true;
            requestedNetworkRevision = plugin.network.directoryRevision();
            nextPoll = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(
                Math.max(3, plugin.getConfig().getLong("refresh.directory-seconds", 10)));
            ListServersRequest request = query.request(viewer, LobbyUi.GRID.size());
            Set<String> matches = scope == DirectoryQuery.Scope.SPECTATE ? plugin.network.runningMatches() : Set.of();
            plugin.receive(player, fetchPage(request, matches, 8), result -> {
                if (requestSerial != serial) return;
                loading = false;
                page = result;
                refresh();
            }, failure -> {
                if (requestSerial != serial) return;
                loading = false;
                if (query.pageNumber() > 1 && LobbyPlugin.cause(failure) instanceof NexusRpcException rpc
                    && rpc.code().equals("invalid_argument")) {
                    query.reset();
                    navigate();
                } else {
                    error = page == null;
                    refresh();
                }
            });
        }

        private CompletableFuture<ListServersResponse> fetchPage(ListServersRequest request, Set<String> matches, int budget) {
            return plugin.backend.rpc().listServers(request).thenCompose(result -> {
                String next = result.getNextPageToken();
                if (budget <= 1 || next.isBlank() || next.equals(request.getPage().getPageToken()) || !visible(result, matches).isEmpty()) {
                    return CompletableFuture.completedFuture(result);
                }
                return fetchPage(request.toBuilder().setPage(request.getPage().toBuilder().setPageToken(next)).build(), matches, budget - 1);
            });
        }

        private List<Server> visible(ListServersResponse response, Set<String> matches) {
            return response.getServersList().stream().filter(server -> switch (scope) {
                case PUBLIC -> server.getVisibility() == Visibility.VISIBILITY_PUBLIC;
                case PERSONAL -> ServerAccess.of(server, viewer) != ServerAccess.GUEST;
                case SPECTATE -> matches.contains(server.getId()) || server.getGameState() == GAME_STATE_IN_GAME;
            }).limit(LobbyUi.GRID.size()).toList();
        }
    }

    /** Menu icon override id: paused servers use their own entry under {@code icons} in menus.yml. */
    static String iconId(Server server) {
        return PlanPause.marks(server) ? "server-paused" : "server";
    }

    Material serverIcon(Server server) {
        return PlanPause.marks(server) ? Material.BARRIER : ui.gameIcon(server.getGameType(), Material.GRASS_BLOCK);
    }

    /** The server's name, with a badge while its owner's plan keeps it paused. */
    Component serverTitle(Player player, Server server) {
        return ui.text(player, PlanPause.marks(server) ? "server.name-paused" : "server.name", "server", server.getDisplayName());
    }

    List<Component> lore(Player player, Server server, boolean personal) {
        List<Component> lore = new ArrayList<>();
        lore.add(ui.text(player, "server.type", "game", ui.gameName(server.getGameType()),
            "owner", plugin.identity.display(server.getOwnerUuid(), "Nexus")));
        lore.add(ui.text(player, "server.population", "online", Integer.toString(server.getOnlinePlayers()),
            "max", Integer.toString(server.getMaxPlayers())));
        if (PlanPause.marks(server)) {
            // A paused world reports "sleeping", but joining cannot wake it.
            lore.add(ui.text(player, server.getOwnerUuid().equals(LobbyPlayers.id(player))
                ? "server.paused.owner" : "server.paused.other"));
        } else {
            lore.add(ui.text(player, "server.phase", "phase", ui.phase(player, server.getPhase())));
        }
        if (personal) {
            lore.add(role(player, ServerAccess.of(server, LobbyPlayers.id(player))));
        }
        if (!server.getMotd().isBlank()) lore.add(ui.text(player, "server.motd", "motd", preview(server.getMotd())));
        List<String> tags = PlanPause.visibleTags(server);
        if (!tags.isEmpty()) lore.add(ui.text(player, "server.tags", "tags", preview(String.join(" · ", tags))));
        return lore;
    }

    Component role(Player player, ServerAccess role) {
        return ui.text(player, "server.role", "role", ui.plain(player, "server.roles." + role.label));
    }

    private static String preview(String value) {
        String clean = value.replaceAll("\\R", " ");
        return clean.length() <= 52 ? clean : clean.substring(0, clean.offsetByCodePoints(0, Math.min(50, clean.codePointCount(0, clean.length())))) + "…";
    }
}
