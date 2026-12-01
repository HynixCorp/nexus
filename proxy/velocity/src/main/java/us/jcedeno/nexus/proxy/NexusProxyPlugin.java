package us.jcedeno.nexus.proxy;

import com.github.benmanes.caffeine.cache.Ticker;
import com.google.inject.Inject;
import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.player.*;
import com.velocitypowered.api.event.proxy.*;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.InboundConnection;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.scheduler.ScheduledTask;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import us.jcedeno.nexus.client.*;
import us.jcedeno.nexus.proto.v1.*;
import static us.jcedeno.nexus.client.NexusEvents.*;

/** Velocity edge for the Nexus server directory, player routing and network commands. */
@Plugin(id = "nexus-proxy", name = "NexusProxy", version = "0.1.0", authors = {"jcedeno"},
        description = "Dynamic server registry, hostname routing, wake-on-join and matchmaking for Nexus")
public final class NexusProxyPlugin {
    final ProxyServer proxy;
    final Logger log;
    private final Path dir;
    private final Map<Player, net.kyori.adventure.text.Component> arrivalNotices = new ConcurrentHashMap<>();
    private final List<NexusEvents.Subscription> subscriptions = new ArrayList<>();
    private final Map<Player, Set<String>> kicked = new ConcurrentHashMap<>();
    // Each asynchronous /join is valid only until the next routing intent for this session.
    private final Map<Player, RegisteredServer> assignments = new ConcurrentHashMap<>();
    private final Map<Player, Object> intents = new ConcurrentHashMap<>();
    private volatile boolean online;
    volatile ProxySettings settings;
    volatile Messages messages;
    ControlPlaneClient api;
    NexusEvents events;
    ServerRegistry registry;
    private WakeQueue wakes;
    private PlayerLocations locations;
    private volatile HostResolver resolver;
    private Metrics metrics;
    private ProxyModeration moderation;
    private ScheduledTask maintenance;
    private long lastReconcile;
    private long lastRefresh;

    /** Velocity injects the plugin data directory and shared proxy services. */
    @Inject public NexusProxyPlugin(ProxyServer proxy, Logger logger, @DataDirectory Path dir) {
        this.proxy = proxy;
        this.log = logger;
        this.dir = dir;
    }

    /** Subscribes before listing servers so the startup snapshot cannot overwrite concurrent events. */
    @Subscribe public EventTask onInit(ProxyInitializeEvent ignored) throws Exception {
        settings = ProxySettings.load(dir, System.getenv());
        messages = Messages.load(dir);
        api = new HttpControlPlaneClient(settings.api(), settings.token());
        try {
            events = new NatsNexusEvents(settings.nats());
            locations = new PlayerLocations(proxy, settings, log);
            registry = new ServerRegistry(proxy, api, events, log);
            wakes = new WakeQueue(registry);
            metrics = new Metrics(settings, proxy::getPlayerCount);
            resolver = resolver(settings);
            online = true;
            subscribe();
            new ProxyCommands(this).register();
            if (settings.moderation().enabled()) {
                moderation = new ProxyModeration(this);
                moderation.start();
            }
            lastReconcile = System.nanoTime();
            lastRefresh = lastReconcile;
            maintenance = proxy.getScheduler().buildTask(this, this::tick).repeat(Duration.ofSeconds(1)).schedule();
            return EventTask.resumeWhenComplete(reconcile());
        } catch (Exception failure) {
            stop();
            throw failure;
        }
    }

    private HostResolver resolver(ProxySettings config) {
        return new HostResolver(request -> {
            long start = System.nanoTime();
            return api.resolveHost(request).whenComplete((reply, failure) -> {
                metrics.resolves.increment();
                metrics.nanos.add(System.nanoTime() - start);
                if (reply != null && reply.getWaking()) metrics.waking.increment();
            });
        }, config.pingTtl(), config.loginTtl(), Ticker.systemTicker());
    }

    synchronized boolean reload() throws Exception {
        var next = ProxySettings.load(dir, System.getenv());
        if (!settings.api().equals(next.api()) || !settings.nats().equals(next.nats())
                || !settings.id().equals(next.id()) || !settings.token().equals(next.token())
                || !settings.moderation().sameCredentials(next.moderation())
                || settings.port() != next.port() || !settings.bind().equals(next.bind())) return false;
        Messages lang = Messages.load(dir);
        resolver = resolver(next);
        messages = lang;
        settings = next;
        if (moderation != null) moderation.reload(next.moderation());
        reconcile();
        return true;
    }

    private CompletableFuture<Void> reconcile() {
        return registry.reconcile().exceptionally(e -> {
            log.warn("Server reconciliation failed, keeping the previous directory", e);
            return null;
        });
    }

    private synchronized void tick() {
        if (!online) return;
        long now = System.nanoTime();
        if (now - lastReconcile >= settings.reconcile().toNanos()) {
            lastReconcile = now;
            reconcile();
        }
        if (now - lastRefresh >= settings.refresh().toNanos()) {
            lastRefresh = now;
            proxy.getAllPlayers().forEach(locations::refresh);
        }
        wakes.tick(messages);
    }

    private void subscribe() {
        subscriptions.add(events.subscribe(SUBJECT_SERVER_LIFECYCLE, ServerLifecycleEvent.parser(), e -> {
            registry.lifecycle(e);
            resolver.invalidate();
            wakes.lifecycle(e, messages);
        }));
        subscriptions.add(events.subscribe(SUBJECT_PLAYER_ASSIGN, PlayerAssignmentEvent.parser(), e -> {
            var local = e.getPlayersList().stream().map(p -> local(p.getUuid())).flatMap(Optional::stream).distinct().toList();
            if (local.isEmpty()) return;
            target(e.getServerId(), e.getAddress()).whenComplete((server, failure) -> local.forEach(player -> {
                if (!player.isActive()) return;
                if (failure != null || server.isEmpty()) { player.sendMessage(messages.get("unavailable")); return; }
                cancelIntent(player);
                if (!e.getMessage().isEmpty()) player.sendMessage(messages.remote(e.getMessage()));
                RegisteredServer destination = server.get();
                assignments.put(player, destination);
                player.createConnectionRequest(destination).connectWithIndication().whenComplete((ok, err) ->
                        assignments.remove(player, destination));
            }));
        }));
        subscriptions.add(events.subscribe(SUBJECT_PLAYER_MESSAGE, PlayerMessageEvent.parser(), e -> {
            var text = messages.remote(e.getMinimessage());
            e.getPlayerUuidsList().forEach(id -> local(id).ifPresent(p -> p.sendMessage(text)));
        }));
        subscriptions.add(events.subscribe(SUBJECT_BROADCAST, BroadcastEvent.parser(), e -> {
            var text = messages.remote(e.getMinimessage());
            Set<String> ids = Set.copyOf(e.getServerIdsList());
            proxy.getAllPlayers().stream().filter(p -> ids.isEmpty() || ids.contains(currentId(p)))
                    .forEach(p -> p.sendMessage(text));
        }));
        subscriptions.add(events.subscribe(SUBJECT_PARTY_PREFIX + "*", PartyEvent.parser(), this::partyEvent));
    }

    private void partyEvent(PartyEvent e) {
        var local = e.getMemberUuidsList().stream().distinct().map(this::local).flatMap(Optional::stream).toList();
        if (local.isEmpty()) return;
        if (e.getType().equals("warp")) {
            target(e.getTargetServerId(), Address.getDefaultInstance()).whenComplete((server, failure) -> {
                for (Player p : local) {
                    if (!p.isActive() || currentId(p).equals(e.getTargetServerId())) continue;
                    if (failure != null || server.isEmpty()) { p.sendMessage(messages.get("unavailable")); continue; }
                    cancelIntent(p);
                    connect(p, server.get());
                }
            });
        } else {
            var text = messages.get(e.getType().equals("invite") ? "party-invite" : "party-update",
                    "id", e.getPartyId(), "name", e.getActor().getName(), "action", e.getType());
            local.forEach(p -> p.sendMessage(text));
        }
    }

    Optional<Player> local(String id) {
        try { return proxy.getPlayer(UUID.fromString(id)); }
        catch (IllegalArgumentException invalid) { return Optional.empty(); }
    }

    CompletableFuture<Optional<RegisteredServer>> target(String id, Address address) {
        var registered = registry.assigned(id, address);
        if (registered.isPresent()) return CompletableFuture.completedFuture(registered);
        return api.getServer(id).thenApply(registry::resolved);
    }

    static String currentId(Player p) {
        return p.getCurrentServer().map(s -> s.getServerInfo().getName()).orElse("");
    }

    private Optional<String> host(InboundConnection connection) {
        return connection.getVirtualHost().map(java.net.InetSocketAddress::getHostString)
                .flatMap(h -> HostRouting.dedicated(h, settings.defaultHosts()));
    }

    /** Chooses a dedicated target or a load-balanced lobby before Velocity connects the player. */
    @Subscribe public EventTask onInitial(PlayerChooseInitialServerEvent e) {
        if (!online) return null;
        var host = host(e.getPlayer());
        if (host.isEmpty()) { lobby(e.getPlayer(), e); return null; }
        return EventTask.resumeWhenComplete(join(e.getPlayer(), host.get(), e));
    }

    CompletableFuture<Void> join(Player p, String host, PlayerChooseInitialServerEvent initial) {
        var intent = new Object();
        intents.put(p, intent);
        wakes.cancel(p);
        return resolver.login(host, p.getUniqueId()).handle((reply, failure) -> {
            if (!online || !p.isActive() || intents.get(p) != intent) return null;
            if (failure != null) {
                notice(p, initial, messages.get("error"));
                if (initial != null) lobby(p, initial);
                return null;
            }
            switch (HostRouting.action(reply)) {
                case DENY -> {
                    if (initial != null) initial.setInitialServer(null);
                    p.disconnect(messages.remote(reply.getDenyReason()));
                }
                case CONNECT -> {
                    var server = registry.resolved(reply.getServer());
                    if (server.isPresent()) route(p, server.get(), initial);
                    else {
                        notice(p, initial, messages.get("unavailable"));
                        if (initial != null) lobby(p, initial);
                    }
                }
                case UNKNOWN, UNAVAILABLE -> {
                    notice(p, initial, messages.get(reply.hasServer() ? "unavailable" : "unknown", "host", host));
                    lobby(p, initial);
                }
                case WAIT -> {
                    var lobby = registry.lobby(settings, Set.of());
                    if (lobby.isEmpty()) {
                        var text = messages.get("no-wait-lobby", "name", reply.getServer().getDisplayName(), "eta",
                                Long.toString(reply.getEstimatedReadySeconds() > 0 ? reply.getEstimatedReadySeconds() : settings.estimate().toSeconds()));
                        if (initial != null) { initial.setInitialServer(null); p.disconnect(text); }
                        else p.sendMessage(text);
                    } else {
                        boolean inLobby = initial == null && currentId(p).equals(lobby.get().getServerInfo().getName());
                        wakes.begin(p, host, reply, settings, messages, inLobby);
                        route(p, lobby.get(), initial);
                    }
                }
            }
            return null;
        });
    }

    private void notice(Player p, PlayerChooseInitialServerEvent initial, net.kyori.adventure.text.Component text) {
        if (initial != null) arrivalNotices.put(p, text);
        else p.sendMessage(text);
    }

    void cancelIntent(Player p) {
        intents.remove(p);
        wakes.cancel(p);
    }

    void lobby(Player p, PlayerChooseInitialServerEvent initial) {
        var lobby = registry.lobby(settings, Set.of());
        if (lobby.isPresent()) route(p, lobby.get(), initial);
        else if (initial != null) { initial.setInitialServer(null); p.disconnect(messages.get("no-lobby")); }
        else p.sendMessage(messages.get("no-lobby"));
    }

    private void route(Player p, RegisteredServer server, PlayerChooseInitialServerEvent initial) {
        if (initial != null) initial.setInitialServer(server);
        else if (!currentId(p).equals(server.getServerInfo().getName())) connect(p, server);
    }

    void connect(Player p, RegisteredServer server) {
        if (p.isActive()) p.createConnectionRequest(server).connectWithIndication();
    }

    /** Applies lifecycle and private-world access checks to direct backend transfers, including BungeeCord Connect. */
    @Subscribe public EventTask onPreConnect(ServerPreConnectEvent e) {
        if (!online || !e.getResult().isAllowed()) return null;
        var requested = e.getResult().getServer().orElseThrow();
        String id = requested.getServerInfo().getName();
        var description = registry.description(id);
        if (description.isEmpty() && !registry.owns(id)) return null;
        var ready = registry.ready(id);
        if (ready.isEmpty() || description.isEmpty()) {
            e.setResult(ServerPreConnectEvent.ServerResult.denied());
            e.getPlayer().sendMessage(messages.get("unavailable"));
            return null;
        }
        var server = description.orElseThrow();
        if (server.getKind() == ServerKind.SERVER_KIND_UNSPECIFIED && !assignments.remove(e.getPlayer(), requested)) {
            // A trusted assignment supplied an address before the directory supplied its access policy.
            return EventTask.resumeWhenComplete(api.getServer(id).thenCompose(metadata -> {
                var updated = registry.resolved(metadata);
                if (!metadata.getId().equals(id) || updated.isEmpty()) {
                    e.setResult(ServerPreConnectEvent.ServerResult.denied());
                    return CompletableFuture.completedFuture(null);
                }
                return authorize(e, metadata, updated.get());
            }).exceptionally(error -> {
                e.setResult(ServerPreConnectEvent.ServerResult.denied());
                e.getPlayer().sendMessage(messages.get("unavailable"));
                return null;
            }));
        }
        return EventTask.resumeWhenComplete(authorize(e, server, ready.get()));
    }

    private CompletableFuture<Void> authorize(ServerPreConnectEvent e, Server server, RegisteredServer ready) {
        if (server.getVisibility() != Visibility.VISIBILITY_PRIVATE) {
            e.setResult(ServerPreConnectEvent.ServerResult.allowed(ready));
            return CompletableFuture.completedFuture(null);
        }
        String host = server.getHostnamesCount() > 0 ? server.getHostnames(0) : server.getSlug() + "." + settings.domains().getFirst();
        return resolver.login(HostRouting.normalize(host), e.getPlayer().getUniqueId())
                .handle((reply, error) -> {
                    var current = registry.ready(server.getId());
                    if (error == null && current.isPresent() && HostRouting.action(reply) == HostRouting.Action.CONNECT
                            && reply.getServer().getId().equals(server.getId())) {
                        e.setResult(ServerPreConnectEvent.ServerResult.allowed(current.get()));
                    } else {
                        e.setResult(ServerPreConnectEvent.ServerResult.denied());
                        e.getPlayer().sendMessage(reply != null && !reply.getDenyReason().isEmpty()
                                ? messages.remote(reply.getDenyReason()) : messages.get("unavailable"));
                    }
                    return null;
                });
    }

    /** Redirects kicks without retrying the failed endpoint in a loop. */
    @Subscribe public void onKick(KickedFromServerEvent e) {
        if (!online) return;
        var p = e.getPlayer();
        var tried = kicked.computeIfAbsent(p, ignored -> ConcurrentHashMap.newKeySet());
        tried.add(e.getServer().getServerInfo().getName());
        if (e.kickedDuringServerConnect() && p.getCurrentServer().isPresent()
                && !currentId(p).equals(e.getServer().getServerInfo().getName())) {
            var currentLobby = registry.lobby(settings, tried);
            if (currentLobby.isEmpty() || currentId(p).equals(currentLobby.get().getServerInfo().getName())) {
                e.setResult(KickedFromServerEvent.Notify.create(messages.get("unavailable")));
                kicked.remove(p);
                return;
            }
        }
        registry.lobby(settings, tried).ifPresent(server ->
                e.setResult(KickedFromServerEvent.RedirectPlayer.create(server, messages.get("fallback"))));
    }

    /** Renders host-scoped status without leaking the default proxy's player sample. */
    @Subscribe public EventTask onPing(ProxyPingEvent e) {
        if (!online) return null;
        var host = host(e.getConnection());
        if (host.isEmpty()) return null;
        return EventTask.resumeWhenComplete(resolver.ping(host.get()).thenAccept(reply -> {
            if (!reply.hasServer() || !reply.getDenyReason().isBlank()) return;
            var server = reply.getServer();
            var hb = events.serverStatus(server.getId()).map(ServerHeartbeatEvent::getHeartbeat);
            var ping = e.getPing().asBuilder().clearSamplePlayers();
            var text = switch (server.getPhase()) {
                case SERVER_PHASE_READY -> messages.get("ping-ready", "name", server.getDisplayName(), "motd", server.getMotd());
                case SERVER_PHASE_HIBERNATED -> messages.get("ping-sleeping");
                case SERVER_PHASE_STARTING, SERVER_PHASE_RESTORING, SERVER_PHASE_PENDING ->
                        messages.get("ping-starting", "eta", Long.toString(reply.getEstimatedReadySeconds() > 0
                                ? reply.getEstimatedReadySeconds() : settings.estimate().toSeconds()));
                default -> messages.get("ping-unavailable", "name", server.getDisplayName());
            };
            boolean running = server.getPhase() == ServerPhase.SERVER_PHASE_READY || server.getPhase() == ServerPhase.SERVER_PHASE_DRAINING;
            e.setPing(ping.description(text).onlinePlayers(running ? hb.map(InstanceHeartbeat::getPlayersCount)
                    .orElse(server.getOnlinePlayers()) : 0).maximumPlayers(hb.map(InstanceHeartbeat::getMaxPlayers)
                    .filter(n -> n > 0).orElse(server.getMaxPlayers())).build());
        }).exceptionally(failure -> null));
    }

    /** Updates the profile asynchronously at login. */
    @Subscribe public void onLogin(PostLoginEvent e) {
        if (!online) return;
        var player = e.getPlayer();
        var request = TouchProfileRequest.newBuilder().setPlayer(PlayerLocations.ref(player)).setProxyId(settings.id())
                .setLocale(Optional.ofNullable(player.getEffectiveLocale()).orElse(Locale.US).toLanguageTag()).build();
        api.touchProfile(request).exceptionally(failure -> { log.warn("TouchProfile failed for {}", player.getUniqueId(), failure); return null; });
    }

    /** Publishes the new location and checks for a wake that completed during initial connection. */
    @Subscribe public void onSwitch(ServerPostConnectEvent e) {
        if (!online) return;
        kicked.remove(e.getPlayer());
        locations.refresh(e.getPlayer());
        var notice = arrivalNotices.remove(e.getPlayer());
        if (notice != null) e.getPlayer().sendMessage(notice);
        wakes.arrived(e.getPlayer(), messages);
    }

    /** Releases pending transfers and conditionally removes the disconnected session's KV key. */
    @Subscribe public void onDisconnect(DisconnectEvent e) {
        if (!online) return;
        var p = e.getPlayer();
        cancelIntent(p);
        kicked.remove(p);
        assignments.remove(p);
        arrivalNotices.remove(p);
        locations.disconnect(p);
    }

    /** Closes subscriptions, tasks, transport clients and the metrics listener. */
    @Subscribe public void onShutdown(ProxyShutdownEvent ignored) { stop(); }

    private synchronized void stop() {
        online = false;
        if (maintenance != null) maintenance.cancel();
        subscriptions.forEach(NexusEvents.Subscription::close);
        subscriptions.clear();
        if (wakes != null) wakes.close();
        if (locations != null) locations.close();
        if (registry != null) registry.close();
        if (moderation != null) moderation.close();
        if (events != null) events.close();
        if (api != null) api.close();
        if (metrics != null) metrics.close();
        kicked.clear();
        intents.clear();
        assignments.clear();
        arrivalNotices.clear();
    }
}
