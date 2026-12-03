package us.jcedeno.nexus.proxy;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.google.inject.Inject;
import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.player.*;
import com.velocitypowered.api.event.proxy.*;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.Dependency;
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
import us.jcedeno.nexus.client.social.SocialClient;
import us.jcedeno.nexus.proxy.social.ProxySocial;
import us.jcedeno.nexus.proto.v1.*;
import us.jcedeno.nexus.proxy.assignment.AssignmentChannel;
import us.jcedeno.nexus.proxy.bedrock.BedrockChannel;
import us.jcedeno.nexus.proxy.bedrock.BedrockInvites;
import us.jcedeno.nexus.proxy.bedrock.BedrockPlayers;
import us.jcedeno.nexus.proxy.bedrock.BedrockAdmission;
import static us.jcedeno.nexus.client.NexusEvents.*;

/** Velocity edge for the Nexus server directory, player routing and network commands. */
@Plugin(id = "nexus-proxy", name = "NexusProxy", version = "0.1.0", authors = {"jcedeno"},
        description = "Dynamic server registry, hostname routing, wake-on-join and matchmaking for Nexus",
        dependencies = @Dependency(id = "floodgate", optional = true))
public final class NexusProxyPlugin {
    final ProxyServer proxy;
    final Logger log;
    private final Path dir;
    private final AssignmentChannel assignments = new AssignmentChannel();
    private final Map<Player, net.kyori.adventure.text.Component> arrivalNotices = new ConcurrentHashMap<>();
    private final List<NexusEvents.Subscription> subscriptions = new ArrayList<>();
    private final Map<Player, Set<String>> kicked = new ConcurrentHashMap<>();
    private final Map<Player, RoutingSession> routes = new ConcurrentHashMap<>();
    private volatile boolean online;
    private volatile boolean subscriptionsReady;
    private CompletableFuture<Void> directorySync = CompletableFuture.completedFuture(null);
    volatile ProxySettings settings;
    volatile Messages messages;
    ControlPlaneClient api;
    NexusEvents events;
    ServerRegistry registry;
    private WakeQueue wakes;
    private PlayerLocations locations;
    private volatile HostResolver resolver;
    private final AsyncCache<String, Server> transferRecords = Caffeine.newBuilder()
            .maximumSize(4096).expireAfterWrite(Duration.ofMillis(250)).buildAsync();
    private final Metrics.InitialJoins<Player> initialJoins = new Metrics.InitialJoins<>();
    private Metrics metrics;
    private ProxyModeration moderation;
    private ProxySocial social;
    private ProxyRoles roles;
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
            events = new NatsNexusEvents(BrokerOptions.parse(settings.nats()), this::resubscribed);
            assignments.register(proxy, this);
            BedrockPlayers.initialize(proxy);
            new BedrockChannel().register(proxy, this);
            var startup = startRouting(new PlayerLocations(proxy, settings, log));
            new ProxyCommands(this).register();
            social = new ProxySocial(proxy, this, SocialClient.connect(settings.api(), settings.token()), events,
                    source -> (key, values) -> messages.forSource(source).get(key, values), (players, server) -> transfer(players, server, "", ""), log);
            if (settings.rolesEnabled()) {
                roles = new ProxyRoles(this, api, startupCatalog());
                roles.start();
            }
            if (settings.moderation().enabled()) {
                moderation = new ProxyModeration(this);
                moderation.start();
            }
            lastReconcile = System.nanoTime();
            lastRefresh = lastReconcile;
            maintenance = proxy.getScheduler().buildTask(this, this::tick).repeat(Duration.ofSeconds(1)).schedule();
            // A broker outage must still allow Velocity to start and receive shutdown events.
            return EventTask.resumeWhenComplete(startup.copy().completeOnTimeout(null, 5, TimeUnit.SECONDS));
        } catch (Exception failure) {
            stop();
            throw failure;
        }
    }

    /** A malformed role override must not keep the proxy down: fall back to the canonical catalog. */
    private us.jcedeno.nexus.client.roles.RoleCatalog startupCatalog() {
        try {
            return ProxyRoles.loadCatalog(dir, log);
        } catch (java.io.IOException | IllegalArgumentException invalid) {
            log.error("Ignoring the roles.json override and using the canonical role catalog: {}", invalid.getMessage());
            return us.jcedeno.nexus.client.roles.RoleCatalog.defaults();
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
                || !settings.moderation().sameCredentials(next.moderation()) || settings.rolesEnabled() != next.rolesEnabled()
                || settings.port() != next.port() || !settings.bind().equals(next.bind())) return false;
        Messages lang = Messages.load(dir);
        var catalog = roles == null ? null : ProxyRoles.loadCatalog(dir, log);
        resolver = resolver(next);
        messages = lang;
        settings = next;
        if (moderation != null) moderation.reload(next.moderation());
        if (roles != null) roles.reload(catalog);
        reconcile();
        return true;
    }

    private synchronized CompletableFuture<Void> reconcile() {
        if (directorySync.isDone()) directorySync = refreshDirectory();
        return directorySync;
    }

    private CompletableFuture<Void> refreshDirectory() {
        return registry.reconcile().exceptionally(e -> {
            log.warn("Server reconciliation failed, keeping the previous directory", e);
            return null;
        });
    }

    CompletableFuture<Void> startRouting(PlayerLocations locations) throws java.io.IOException {
        this.locations = locations;
        registry = new ServerRegistry(proxy, api, events, log);
        wakes = new WakeQueue(registry);
        metrics = new Metrics(settings, proxy::getPlayerCount, initialJoins);
        resolver = resolver(settings);
        online = true;
        subscribe();
        return CompletableFuture.allOf(subscriptions.stream().map(NexusEvents.Subscription::ready)
                .toArray(CompletableFuture[]::new)).thenCompose(ignored -> {
                    synchronized (this) {
                        if (!online) return CompletableFuture.completedFuture(null);
                        subscriptionsReady = true;
                        return reconcile();
                    }
                });
    }

    boolean routingReady() { return online && subscriptionsReady; }

    synchronized void resubscribed() {
        // Role events published while the broker was unreachable are lost.
        if (roles != null) roles.refreshOnline();
        if (!routingReady()) return;
        resolver.invalidate();
        // If a page was requested before reconnect, follow it with a fresh snapshot.
        directorySync = directorySync.thenCompose(ignored -> online ? refreshDirectory() : CompletableFuture.completedFuture(null));
    }

    private synchronized void tick() {
        if (!routingReady()) return;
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
        if (roles != null) roles.tick(settings.rolesRefresh());
    }

    private void subscribe() {
        subscriptions.add(events.subscribe(SUBJECT_SERVER_LIFECYCLE, ServerLifecycleEvent.parser(), e -> {
            registry.lifecycle(e);
            resolver.invalidate();
            transferRecords.synchronous().invalidate(e.getServer().getId());
            wakes.lifecycle(e, messages);
        }));
        subscriptions.add(events.subscribe(SUBJECT_PLAYER_ASSIGN, PlayerAssignmentEvent.parser(), e -> {
            transfer(e.getPlayersList().stream().map(PlayerRef::getUuid).toList(),
                    e.getServerId(), e.getTicketId(), e.getMessage(), e.getMatch());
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
        if (e.getType().equals("warp")) {
            transfer(e.getMemberUuidsList(), e.getTargetServerId(), "", "");
            return;
        }
        var local = e.getMemberUuidsList().stream().distinct().map(this::local).flatMap(Optional::stream).toList();
        local.forEach(p -> {
            var text = messages.forSource(p);
            boolean invite = e.getType().equals("invite");
            var body = text.get(invite ? "party-invite" : "party-update",
                "id", e.getPartyId(), "name", e.getActor().getName(), "action", e.getType());
            if (!invite || !BedrockInvites.show(proxy, p, e.getPartyId(), text.get("bedrock-party-title"),
                    body, text.get("bedrock-party-accept"), text.get("bedrock-party-dismiss"))) p.sendMessage(body);
        });
    }

    Optional<Player> local(String id) {
        try { return proxy.getPlayer(UUID.fromString(id)); }
        catch (IllegalArgumentException invalid) { return Optional.empty(); }
    }

    private record Transfer(Player player, RoutingSession session, long generation) {}

    synchronized void transfer(List<String> players, String id, String ticket, String message) {
        transfer(players, id, ticket, message, MatchAssignment.getDefaultInstance());
    }

    private synchronized void transfer(List<String> players, String id, String ticket, String message, MatchAssignment match) {
        if (!routingReady()) return;
        List<Transfer> pending = new ArrayList<>();
        for (String uuid : new LinkedHashSet<>(players)) {
            Player player = local(uuid).orElse(null);
            if (player == null || !player.isActive()) continue;
            RoutingSession session = routes.get(player);
            if (session == null) continue;
            long generation = session.beginTransfer(ticket, id);
            if (generation != 0) wakes.cancel(player);
            if (id.equals(currentId(player)) && !id.isEmpty()) {
                if (generation != 0) player.getCurrentServer().ifPresent(connection -> assignments.deliver(connection, match));
                locations.refresh(player);
                continue;
            }
            if (generation == 0) continue;
            pending.add(new Transfer(player, session, generation));
        }
        if (pending.isEmpty()) return;
        api.getServer(id).whenComplete((server, error) -> {
            for (Transfer attempt : pending) finishTransfer(attempt, id, server, error, ticket, message, match);
        });
    }

    private synchronized void finishTransfer(Transfer t, String id, Server metadata, Throwable failure,
                                             String ticket, String message, MatchAssignment match) {
        Player p = t.player();
        if (!online || !p.isActive() || routes.get(p) != t.session() || !t.session().current(t.generation())) return;
        var destination = failure == null ? registry.assignment(id, metadata, p.getUniqueId()) : Optional.<RegisteredServer>empty();
        if (destination.isEmpty()) {
            metrics.rejected.increment();
            log.warn("Rejected transfer for player {} to server {} (lookup, readiness or access check failed)", p.getUniqueId(), id);
            p.sendMessage(messages.forSource(p).get("unavailable"));
            t.session().retry(t.generation(), ticket);
            return;
        }
        if (!message.isEmpty()) p.sendMessage(messages.remote(message));
        p.createConnectionRequest(destination.get()).connectWithIndication().whenComplete((ok, err) -> {
            synchronized (this) {
                if (err != null || !Boolean.TRUE.equals(ok)) t.session().retry(t.generation(), ticket);
                else if (routes.get(p) == t.session() && t.session().current(t.generation())) {
                    p.getCurrentServer().ifPresent(connection -> assignments.deliver(connection, match));
                }
            }
        });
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
        if (!routingReady()) {
            e.setInitialServer(null);
            e.getPlayer().disconnect(messages.forSource(e.getPlayer()).get("unavailable"));
            return null;
        }
        var host = host(e.getPlayer());
        if (host.isEmpty()) { lobby(e.getPlayer(), e); return null; }
        return EventTask.resumeWhenComplete(join(e.getPlayer(), host.get(), e));
    }

    synchronized CompletableFuture<Void> join(Player p, String host, PlayerChooseInitialServerEvent initial) {
        RoutingSession session = routes.get(p);
        if (!routingReady() || session == null) {
            if (initial == null) p.sendMessage(messages.forSource(p).get("unavailable"));
            else { initial.setInitialServer(null); p.disconnect(messages.forSource(p).get("unavailable")); }
            return CompletableFuture.completedFuture(null);
        }
        long intent = session.begin();
        wakes.cancel(p);
        return resolver.login(host, p.getUniqueId()).handle((reply, failure) ->
                finishJoin(p, session, intent, host, initial, reply, failure));
    }

    private synchronized Void finishJoin(Player p, RoutingSession session, long intent, String host,
                                         PlayerChooseInitialServerEvent initial, ResolveHostResponse reply, Throwable failure) {
        if (!online || !p.isActive() || routes.get(p) != session || !session.current(intent)) return null;
        if (failure != null) {
            notice(p, initial, messages.forSource(p).get("error"));
            if (initial != null) lobby(p, initial);
            return null;
        }
        switch (HostRouting.action(reply)) {
            case DENY -> {
                var reason = messages.remote(reply.getDenyReason());
                if (initial == null) p.sendMessage(reason);
                else { initial.setInitialServer(null); p.disconnect(reason); }
            }
            case CONNECT -> {
                var server = registry.resolved(reply.getServer());
                if (server.isPresent()) route(p, server.get(), initial);
                else {
                    notice(p, initial, messages.forSource(p).get("unavailable"));
                    if (initial != null) lobby(p, initial);
                }
            }
            case UNKNOWN, UNAVAILABLE -> {
                notice(p, initial, messages.forSource(p).get(reply.hasServer() ? "unavailable" : "unknown", "host", host));
                lobby(p, initial);
            }
            case WAIT -> {
                var lobby = registry.lobby(settings, Set.of());
                if (lobby.isEmpty()) {
                    var text = messages.forSource(p).get("no-wait-lobby", "name", reply.getServer().getDisplayName(), "eta",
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
    }

    private void notice(Player p, PlayerChooseInitialServerEvent initial, net.kyori.adventure.text.Component text) {
        if (initial != null) arrivalNotices.put(p, text);
        else p.sendMessage(text);
    }

    synchronized void hub(Player p) {
        RoutingSession session = routes.get(p);
        if (session == null || !routingReady()) return;
        session.begin();
        wakes.cancel(p);
        lobby(p, null);
    }

    private void lobby(Player p, PlayerChooseInitialServerEvent initial) {
        var lobby = registry.lobby(settings, Set.of());
        if (lobby.isPresent()) route(p, lobby.get(), initial);
        else if (initial != null) { initial.setInitialServer(null); p.disconnect(messages.forSource(p).get("no-lobby")); }
        else p.sendMessage(messages.forSource(p).get("no-lobby"));
    }

    private void route(Player p, RegisteredServer server, PlayerChooseInitialServerEvent initial) {
        if (initial != null) initial.setInitialServer(server);
        else if (!currentId(p).equals(server.getServerInfo().getName())) connect(p, server);
    }

    void connect(Player p, RegisteredServer server) {
        if (p.isActive()) p.createConnectionRequest(server).connectWithIndication();
    }

    /** Applies lifecycle and private-world access checks to direct backend transfers, including BungeeCord Connect. */
    @Subscribe public synchronized EventTask onPreConnect(ServerPreConnectEvent e) {
        if (!e.getResult().isAllowed()) return null;
        if (!routingReady()) {
            e.setResult(ServerPreConnectEvent.ServerResult.denied());
            return null;
        }
        var requested = e.getResult().getServer().orElseThrow();
        String id = requested.getServerInfo().getName();
        var description = registry.description(id);
        if (description.isEmpty() && !registry.owns(id)) return null;
        var ready = registry.ready(id);
        if (ready.isEmpty() || description.isEmpty()) {
            e.setResult(ServerPreConnectEvent.ServerResult.denied());
            e.getPlayer().sendMessage(messages.forSource(e.getPlayer()).get("unavailable"));
            return null;
        }
        var server = description.orElseThrow();
        return EventTask.resumeWhenComplete(authorize(e, server, ready.get()));
    }

    private CompletableFuture<Void> authorize(ServerPreConnectEvent e, Server server, RegisteredServer ready) {
        boolean bedrock = BedrockPlayers.isBedrock(e.getPlayer());
        boolean fleet = switch (server.getKind()) {
            case SERVER_KIND_LOBBY, SERVER_KIND_MINIGAME, SERVER_KIND_LIMBO -> true;
            default -> false;
        };
        if (fleet && server.getVisibility() != Visibility.VISIBILITY_PRIVATE && server.getOwnerUuid().isEmpty()) {
            if (bedrock && !BedrockAdmission.allows(server)) denyBedrock(e);
            else e.setResult(ServerPreConnectEvent.ServerResult.allowed(ready));
            return CompletableFuture.completedFuture(null);
        }
        RoutingSession session = routes.get(e.getPlayer());
        long generation = session == null ? 0 : session.generation();
        return transferRecords.get(server.getId(), (id, executor) -> api.getServer(id))
                .handle((record, error) -> {
                    synchronized (this) {
                        if (session == null || routes.get(e.getPlayer()) != session || !session.current(generation)) {
                            e.setResult(ServerPreConnectEvent.ServerResult.denied());
                            return null;
                        }
                        var current = error == null && routingReady() && registry.ready(server.getId()).isPresent()
                                ? registry.assignment(server.getId(), record, e.getPlayer().getUniqueId())
                                : Optional.<RegisteredServer>empty();
                        if (current.isPresent() && bedrock && !BedrockAdmission.allows(record)) {
                            denyBedrock(e);
                        } else if (current.isPresent()) {
                            e.setResult(ServerPreConnectEvent.ServerResult.allowed(current.get()));
                        } else {
                            e.setResult(ServerPreConnectEvent.ServerResult.denied());
                            e.getPlayer().sendMessage(messages.forSource(e.getPlayer()).get(record != null && record.getVisibility() == Visibility.VISIBILITY_PRIVATE
                                    ? "private-world" : "unavailable"));
                        }
                    }
                    return null;
                });
    }

    private void denyBedrock(ServerPreConnectEvent event) {
        event.setResult(ServerPreConnectEvent.ServerResult.denied());
        event.getPlayer().sendMessage(messages.forSource(event.getPlayer()).get("bedrock-java-only"));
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
                e.setResult(KickedFromServerEvent.Notify.create(messages.forSource(e.getPlayer()).get("unavailable")));
                kicked.remove(p);
                return;
            }
        }
        registry.lobby(settings, tried).ifPresent(server ->
                e.setResult(KickedFromServerEvent.RedirectPlayer.create(server, messages.forSource(e.getPlayer()).get("fallback"))));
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
        initialJoins.start(player);
        routes.put(player, new RoutingSession());
        locations.login(player);
        var request = TouchProfileRequest.newBuilder().setPlayer(PlayerLocations.ref(player)).setProxyId(settings.id())
                .setLocale(Optional.ofNullable(player.getEffectiveLocale()).orElse(Locale.US).toLanguageTag()).build();
        // The login's profile carries the player's network roles.
        long rolesTicket = roles == null ? 0 : roles.loginTicket();
        api.touchProfile(request).whenComplete((profile, failure) -> {
            if (failure != null) log.warn("TouchProfile failed for {}", player.getUniqueId(), failure);
            if (roles != null) roles.login(player, failure == null ? profile : null, rolesTicket);
        });
    }

    /** Publishes the new location and checks for a wake that completed during initial connection. */
    @Subscribe public void onSwitch(ServerPostConnectEvent e) {
        if (!online) return;
        initialJoins.finish(e.getPlayer(), true);
        kicked.remove(e.getPlayer());
        locations.refresh(e.getPlayer());
        var notice = arrivalNotices.remove(e.getPlayer());
        if (notice != null) e.getPlayer().sendMessage(notice);
        wakes.arrived(e.getPlayer(), messages);
    }

    /** Releases pending transfers and conditionally removes the disconnected session's KV key. */
    @Subscribe public synchronized void onDisconnect(DisconnectEvent e) {
        if (!online) return;
        var p = e.getPlayer();
        initialJoins.finish(p, false);
        routes.remove(p);
        wakes.cancel(p);
        kicked.remove(p);
        arrivalNotices.remove(p);
        locations.disconnect(p);
    }

    /** Closes subscriptions, tasks, transport clients and the metrics listener. */
    @Subscribe public void onShutdown(ProxyShutdownEvent ignored) { stop(); }

    private synchronized void stop() {
        online = false;
        subscriptionsReady = false;
        if (maintenance != null) maintenance.cancel();
        subscriptions.forEach(NexusEvents.Subscription::close);
        subscriptions.clear();
        if (wakes != null) wakes.close();
        if (locations != null) locations.close();
        if (registry != null) registry.close();
        if (moderation != null) moderation.close();
        if (social != null) social.close();
        if (roles != null) roles.close();
        if (events != null) events.close();
        if (api != null) api.close();
        if (metrics != null) metrics.close();
        kicked.clear();
        routes.clear();
        arrivalNotices.clear();
    }
}
