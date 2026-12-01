package us.jcedeno.nexus.lobby;

import static us.jcedeno.nexus.proto.v1.ServerPhase.*;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.core.plan.PlanPause;
import us.jcedeno.nexus.proto.v1.*;

/** Waits for usable routes and sends a single Velocity-compatible transfer per intent. */
final class LobbyTransfers {
    static final String CHANNEL = "BungeeCord";

    private final LobbyPlugin plugin;
    private final Map<UUID, Pending> waiting = new HashMap<>();

    private static final class Pending {
        final long deadline;
        Server server;
        Server observed;
        LobbyUi.Screen screen;
        boolean authorized;
        boolean polling;

        Pending(Server server, Duration timeout) {
            this.server = server;
            deadline = System.nanoTime() + timeout.toNanos();
        }
    }

    LobbyTransfers(LobbyPlugin plugin) {
        this.plugin = plugin;
    }

    void join(Player player, Server server, Runnable back) {
        if (!canTransfer(player)) return;
        if (server.getPhase() == SERVER_PHASE_READY) {
            cancel(player, false);
            connect(player, server.getId());
            return;
        }
        if (terminal(server.getPhase()) || stopping(server.getPhase())) {
            plugin.ui.say(player, "transfer.unavailable", "phase", plugin.ui.phase(player, server.getPhase()));
            return;
        }
        Pending existing = waiting.get(player.getUniqueId());
        if (existing != null && existing.server.getId().equals(server.getId())) {
            plugin.ui.open(player, existing.screen);
            return;
        }
        Pending pending = waitFor(player, server, back);
        if (server.getPhase() == SERVER_PHASE_HIBERNATED) {
            plugin.ui.say(player, "transfer.wake-request", "server", server.getDisplayName());
            plugin.receive(player, start(player, server), result -> {
                if (!current(player, pending)) return;
                if (result.getPhase() != SERVER_PHASE_READY && !terminal(result.getPhase())) {
                    plugin.ui.say(player, "transfer.waking", "server", server.getDisplayName());
                }
                authorized(player, pending, result);
            }, error -> fail(player, pending, error));
        } else {
            authorized(player, pending, server);
        }
    }

    void created(Player player, Server created, Runnable back) {
        Pending pending = waitFor(player, created, back);
        authorized(player, pending, created);
    }

    void lifecycle(ServerLifecycleEvent event) {
        Server update = event.getServer();
        for (Map.Entry<UUID, Pending> entry : Map.copyOf(waiting).entrySet()) {
            Pending pending = entry.getValue();
            if (!pending.server.getId().equals(update.getId())) continue;
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null) continue;
            pending.observed = event.getChange().equals("deleted")
                ? update.toBuilder().setPhase(SERVER_PHASE_TERMINATED).build() : update;
            if (pending.authorized) update(player, pending, pending.observed);
        }
    }

    void poll() {
        long now = System.nanoTime();
        for (Map.Entry<UUID, Pending> entry : Map.copyOf(waiting).entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            Pending pending = entry.getValue();
            if (player == null) {
                waiting.remove(entry.getKey(), pending);
            } else if (now >= pending.deadline) {
                end(player, pending, "transfer.timeout");
            } else if (pending.authorized && !pending.polling) {
                pending.polling = true;
                Server observation = pending.observed;
                plugin.receive(player, plugin.backend.rpc().getServer(pending.server.getId()), server -> {
                    pending.polling = false;
                    if (pending.observed == observation) update(player, pending, server);
                }, error -> {
                    pending.polling = false;
                    if (LobbyPlugin.cause(error) instanceof NexusRpcException rpc && rpc.code().equals("not_found")) {
                        end(player, pending, "transfer.ended");
                    }
                });
            }
        }
    }

    void cancel(Player player, boolean notify) {
        Pending pending = waiting.remove(player.getUniqueId());
        if (pending != null) {
            if (notify) plugin.ui.say(player, "transfer.cancelled");
            pending.screen.refresh();
        }
    }

    void connect(Player player, String serverId) {
        if (serverId.isBlank()) {
            plugin.ui.say(player, "transfer.ended");
            return;
        }
        if (!canTransfer(player)) return;
        plugin.ui.sound(player, "success");
        if (plugin.backend.standalone()) {
            plugin.ui.say(player, "transfer.dev", "target", serverId);
            return;
        }
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(); DataOutputStream message = new DataOutputStream(bytes)) {
            message.writeUTF("Connect");
            message.writeUTF(serverId);
            player.sendPluginMessage(plugin, CHANNEL, bytes.toByteArray());
            plugin.ui.say(player, "transfer.connect", "target", serverId);
        } catch (IOException | IllegalArgumentException error) {
            plugin.error(player, error);
        }
    }

    String address(Server server) {
        String suffix = "." + plugin.getConfig().getString("play-domain", "play.example.com");
        if (!server.getSlug().isBlank()) {
            String expected = server.getSlug() + suffix;
            for (String hostname : server.getHostnamesList()) {
                if (hostname.equalsIgnoreCase(expected) || hostname.startsWith(server.getSlug() + ".play.")) return hostname;
            }
            if (server.getHostnamesCount() > 0) return server.getHostnames(0);
            return expected;
        }
        return server.getHostnamesCount() > 0 ? server.getHostnames(0) : "";
    }

    private boolean canTransfer(Player player) {
        var session = plugin.players.session(player);
        if (session == null) return false;
        if (session.queue.phase() == QueueState.Phase.IDLE) return true;
        plugin.ui.say(player, "transfer.queue-first");
        return false;
    }

    private CompletableFuture<Server> start(Player player, Server server) {
        String actor = LobbyPlayers.id(player);
        var rpc = plugin.backend.rpc();
        var request = StartServerRequest.newBuilder().setId(server.getId()).setActorUuid(actor).setReason("lobby-join").build();
        var start = rpc.startServer(request);
        if (!plugin.backend.standalone()) return start;
        // The shared standalone fixture still models owner-only StartServer.
        return start.exceptionallyCompose(error -> {
            String host = address(server);
            if (host.isBlank() || !(LobbyPlugin.cause(error) instanceof NexusRpcException failure)
                || !failure.code().equals("permission_denied")
                || (ServerAccess.of(server, actor) == ServerAccess.GUEST && !ServerAccess.allowsGuestWake(server))) {
                return CompletableFuture.failedFuture(error);
            }
            return rpc.resolveHost(ResolveHostRequest.newBuilder().setHostname(host)
                .setIsLogin(true).setPlayerUuid(actor).build()).thenApply(response -> {
                    if (!response.getDenyReason().isBlank() || !response.hasServer()
                        || !response.getServer().getId().equals(server.getId())) {
                        throw new NexusRpcException("permission_denied", "Server access denied");
                    }
                    return response.getServer();
                });
        });
    }

    private Pending waitFor(Player player, Server server, Runnable back) {
        Pending pending = new Pending(server, Duration.ofSeconds(Math.max(10,
            Math.min(600, plugin.getConfig().getLong("transfer.timeout-seconds", 120)))));
        pending.screen = plugin.ui.screen(player, "progress", back, screen -> {
            boolean active = current(player, pending);
            screen.tile("status", 22, active ? Material.CLOCK : Material.PAPER,
                plugin.ui.text(player, "server.name", "server", pending.server.getDisplayName()),
                List.of(plugin.ui.text(player, "transfer.status", "phase",
                    active && pending.server.getPhase() == SERVER_PHASE_HIBERNATED
                        ? plugin.ui.plain(player, "phase.waking") : plugin.ui.phase(player, pending.server.getPhase()))),
                null);
            if (active) screen.action("cancel", 49, Material.BARRIER, "transfer.cancel", () -> {
                cancel(player, true);
                back.run();
            });
            else if (pending.server.getPhase() == SERVER_PHASE_READY) {
                screen.action("join", 49, Material.ENDER_PEARL, "server.join", () -> connect(player, pending.server.getId()));
            }
        });
        waiting.put(player.getUniqueId(), pending);
        plugin.ui.open(player, pending.screen);
        return pending;
    }

    private void authorized(Player player, Pending pending, Server server) {
        if (!current(player, pending)) return;
        pending.authorized = true;
        Server observed = pending.observed;
        if (observed != null && (observed.getPhase() == SERVER_PHASE_READY || terminal(observed.getPhase()))) {
            update(player, pending, observed);
        } else {
            update(player, pending, server);
        }
    }

    private void update(Player player, Pending pending, Server server) {
        if (!current(player, pending)) return;
        pending.server = server;
        if (server.getPhase() == SERVER_PHASE_READY) {
            waiting.remove(player.getUniqueId(), pending);
            pending.screen.refresh();
            connect(player, server.getId());
        } else if (terminal(server.getPhase())) {
            end(player, pending, "transfer.ended");
        } else {
            pending.screen.refresh();
        }
    }

    private void fail(Player player, Pending pending, Throwable error) {
        if (!waiting.remove(player.getUniqueId(), pending)) return;
        pending.screen.refresh();
        if (PlanPause.refused(error, pending.server)) {
            plugin.paused(player, pending.server);
            return;
        }
        if (LobbyPlugin.cause(error) instanceof NexusRpcException rpc) {
            if (rpc.code().equals("resource_exhausted") || rpc.httpStatus() == 429) {
                plugin.ui.say(player, "transfer.wake-limited");
                return;
            }
            if (rpc.code().equals("permission_denied")) {
                plugin.ui.say(player, "transfer.wake-denied");
                return;
            }
            if (rpc.code().equals("unimplemented")) {
                plugin.ui.say(player, "transfer.wake-unavailable");
                String address = address(pending.server);
                if (!address.isBlank() && ServerAccess.acceptsGuests(pending.server)) {
                    player.sendMessage(plugin.ui.text(player, "transfer.address-fallback", "host", address)
                        .clickEvent(ClickEvent.copyToClipboard(address))
                        .hoverEvent(HoverEvent.showText(plugin.ui.text(player, "server.copy-help"))));
                }
                return;
            }
        }
        plugin.error(player, error);
    }

    private void end(Player player, Pending pending, String message) {
        if (!waiting.remove(player.getUniqueId(), pending)) return;
        pending.screen.refresh();
        plugin.ui.say(player, message, "server", pending.server.getDisplayName());
    }

    private boolean current(Player player, Pending pending) {
        return waiting.get(player.getUniqueId()) == pending;
    }

    private static boolean terminal(ServerPhase phase) {
        return phase == SERVER_PHASE_TERMINATED || phase == SERVER_PHASE_FAILED;
    }

    private static boolean stopping(ServerPhase phase) {
        return phase == SERVER_PHASE_STOPPING || phase == SERVER_PHASE_DRAINING || phase == SERVER_PHASE_HIBERNATING;
    }
}
