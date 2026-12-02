package us.jcedeno.nexus.proxy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import us.jcedeno.nexus.client.ControlPlaneClient;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.proto.v1.*;
import static us.jcedeno.nexus.proto.v1.ServerPhase.*;

/** Reconciles only plugin-owned registrations. Events received during pagination take precedence. */
final class ServerRegistry {
    private final ProxyServer proxy;
    private final ControlPlaneClient api;
    private final NexusEvents events;
    private final Logger log;
    private final Map<String, ServerInfo> managed = new HashMap<>();
    private final Map<String, Server> catalog = new HashMap<>();
    // Retain recent departures long enough to discard in-flight READY replies and assignments.
    private final Cache<String, Boolean> departed = Caffeine.newBuilder().maximumSize(16384)
            .expireAfterWrite(java.time.Duration.ofSeconds(10)).build();
    private Set<String> touched;
    private boolean closed;

    ServerRegistry(ProxyServer proxy, ControlPlaneClient api, NexusEvents events, Logger log) {
        this.proxy = proxy;
        this.api = api;
        this.events = events;
        this.log = log;
    }

    synchronized CompletableFuture<Void> reconcile() {
        if (closed || touched != null) return CompletableFuture.completedFuture(null);
        touched = new HashSet<>();
        var snapshot = new HashMap<String, Server>();
        return page("", new HashSet<>(), snapshot).whenComplete((unused, failure) -> {
            synchronized (this) {
                try {
                    if (!closed && failure == null) {
                        snapshot.forEach((id, server) -> { if (!touched.contains(id)) apply(server, false); });
                        var previouslyKnown = new HashSet<>(managed.keySet());
                        previouslyKnown.addAll(catalog.keySet());
                        for (String id : previouslyKnown) {
                            if (!touched.contains(id) && !snapshot.containsKey(id)) remove(id, false);
                        }
                    }
                } finally {
                    touched = null;
                }
            }
        });
    }

    private CompletableFuture<Void> page(String token, Set<String> visited, Map<String, Server> snapshot) {
        if (!visited.add(token)) return CompletableFuture.failedFuture(new IllegalStateException("Repeated ListServers cursor"));
        var request = ListServersRequest.newBuilder().addPhases(SERVER_PHASE_READY).addPhases(SERVER_PHASE_DRAINING)
                .setOrderBy("name_asc").setPage(PageRequest.newBuilder().setPageSize(100).setPageToken(token)).build();
        return api.listServers(request).thenCompose(response -> {
            response.getServersList().forEach(server -> snapshot.put(server.getId(), server));
            String next = response.getNextPageToken();
            return next.isEmpty() ? CompletableFuture.completedFuture(null) : page(next, visited, snapshot);
        });
    }

    synchronized void lifecycle(ServerLifecycleEvent event) {
        if (closed || !event.hasServer()) return;
        Server server = event.getServer();
        mark(server.getId());
        apply(server, event.getChange().equals("deleted"));
    }

    private void mark(String id) {
        if (touched != null) touched.add(id);
    }

    private void apply(Server server, boolean deleted) {
        var phase = server.getPhase();
        if (!deleted && (phase == SERVER_PHASE_READY || phase == SERVER_PHASE_DRAINING) && valid(server.getAddress())) {
            departed.invalidate(server.getId());
            catalog.put(server.getId(), server);
            register(server.getId(), server.getAddress());
        } else {
            remove(server.getId(), deleted || phase == SERVER_PHASE_HIBERNATED || phase == SERVER_PHASE_TERMINATED);
        }
    }

    private void remove(String id, boolean gone) {
        departed.put(id, true);
        catalog.remove(id);
        var info = managed.get(id);
        if (info == null) return;
        var handle = proxy.getServer(id);
        if (!gone && handle.isPresent() && !handle.get().getPlayersConnected().isEmpty()) return;
        if (handle.map(RegisteredServer::getServerInfo).filter(info::equals).isPresent()) proxy.unregisterServer(info);
        managed.remove(id);
    }

    synchronized Optional<RegisteredServer> resolved(Server server) {
        if (closed || departed.getIfPresent(server.getId()) != null || server.getPhase() != SERVER_PHASE_READY) return Optional.empty();
        var current = catalog.get(server.getId());
        if (current != null && current.getKind() != ServerKind.SERVER_KIND_UNSPECIFIED) return ready(current.getId());
        mark(server.getId());
        apply(server, false);
        return ready(server.getId());
    }

    synchronized Optional<RegisteredServer> assignment(String id, Server server, UUID player) {
        if (server == null || id.isBlank() || !server.getId().equals(id)
                || !valid(server.getAddress()) || !allows(server, player)) return Optional.empty();
        Server current = catalog.get(id);
        if (current != null && (!current.getAddress().equals(server.getAddress())
                || !allows(current, player) && !addingTournamentSpectator(id, current, server))) {
            return Optional.empty();
        }
        return resolved(server);
    }

    private static boolean addingTournamentSpectator(String id, Server previous, Server latest) {
        // Featured cup membership only grows until retirement. The fresh GetServer
        // response authorizes the viewer even if the lifecycle projection lags.
        return id.startsWith("cup-") && id.equals(previous.getSettingsOrDefault("tournament.arena", ""))
            && id.equals(latest.getSettingsOrDefault("tournament.arena", ""))
            && latest.getSettingsOrDefault("tournament.featured", "").equals("true");
    }

    private static boolean allows(Server server, UUID player) {
        return switch (server.getVisibility()) {
            case VISIBILITY_PUBLIC, VISIBILITY_UNLISTED -> true;
            case VISIBILITY_PRIVATE -> server.getOwnerUuid().equals(player.toString())
                    || server.getMemberUuidsList().contains(player.toString());
            default -> false;
        };
    }

    private Optional<RegisteredServer> register(String id, Address address) {
        if (id.isBlank()) return Optional.empty();
        InetSocketAddress endpoint;
        try {
            endpoint = new InetSocketAddress(java.net.InetAddress.ofLiteral(address.getHost()), address.getPort());
        } catch (IllegalArgumentException hostname) {
            endpoint = InetSocketAddress.createUnresolved(address.getHost(), address.getPort());
        }
        var info = new ServerInfo(id, endpoint);
        var current = proxy.getServer(id);
        if (current.isPresent()) {
            var old = current.get().getServerInfo();
            if (old.equals(info)) return current;
            if (!old.equals(managed.get(id))) {
                log.warn("Dynamic server {} collides with an existing Velocity registration", id);
                return Optional.empty();
            }
            // Equal id, new pod. Occupants can finish on the previous endpoint.
            if (!current.get().getPlayersConnected().isEmpty()) return Optional.of(proxy.createRawRegisteredServer(info));
            proxy.unregisterServer(old);
        }
        var next = proxy.registerServer(info);
        managed.put(id, info);
        return Optional.of(next);
    }

    synchronized Optional<RegisteredServer> ready(String id) {
        var s = catalog.get(id);
        if (s == null || s.getPhase() != SERVER_PHASE_READY) return Optional.empty();
        return register(id, s.getAddress());
    }

    synchronized Optional<RegisteredServer> lobby(ProxySettings settings, Set<String> excluded) {
        var live = new HashMap<String, InstanceHeartbeat>();
        catalog.values().stream().filter(s -> s.getKind() == ServerKind.SERVER_KIND_LOBBY
                || s.getKind() == ServerKind.SERVER_KIND_LIMBO).forEach(s -> events.serverStatus(s.getId())
                .ifPresent(status -> live.put(s.getId(), status.getHeartbeat())));
        var skip = new HashSet<>(excluded);
        while (true) {
            var id = LobbySelector.choose(catalog.values(), live, settings.fleet(), settings.game(), settings.softCapacity(), skip);
            if (id.isEmpty()) break;
            var server = ready(id.get());
            if (server.isPresent()) return server;
            skip.add(id.get());
        }
        return proxy.getConfiguration().getAttemptConnectionOrder().stream()
                .filter(id -> !skip.contains(id) && !managed.containsKey(id) && !catalog.containsKey(id))
                .map(proxy::getServer).flatMap(Optional::stream).findFirst();
    }

    synchronized Optional<Server> description(String id) { return Optional.ofNullable(catalog.get(id)); }

    synchronized boolean owns(String id) { return managed.containsKey(id) || departed.getIfPresent(id) != null; }

    synchronized int size() { return managed.size(); }

    synchronized void close() {
        closed = true;
        for (String id : List.copyOf(managed.keySet())) remove(id, false);
    }

    static boolean valid(Address a) { return !a.getHost().isBlank() && a.getPort() > 0 && a.getPort() <= 65535; }
}
