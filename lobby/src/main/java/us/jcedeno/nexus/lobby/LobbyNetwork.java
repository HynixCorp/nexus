package us.jcedeno.nexus.lobby;

import static us.jcedeno.nexus.client.NexusEvents.*;
import static us.jcedeno.nexus.proto.v1.GameState.GAME_STATE_IN_GAME;
import static us.jcedeno.nexus.proto.v1.ServerPhase.SERVER_PHASE_READY;
import static us.jcedeno.nexus.proto.v1.ServerPhase.SERVER_PHASE_TERMINATED;

import com.google.protobuf.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import us.jcedeno.nexus.client.NexusEvents.Subscription;
import us.jcedeno.nexus.client.economy.EconomyClient;
import us.jcedeno.nexus.proto.v1.*;

/** Combines queue RPCs with a live heartbeat index, repaired periodically from JetStream KV. */
final class LobbyNetwork implements AutoCloseable {
    record Mode(String game, String mode) {}
    private record Live(ServerHeartbeatEvent event, long revision) {}
    private record Changed(ServerLifecycleEvent event, int revision) {}
    private record Count(int players, int open) {
        Count plus(Count other) { return new Count(players + other.players, open + other.open); }
    }

    private final LobbyPlugin plugin;
    private final LobbyBackend backend;
    private final List<Subscription> subscriptions = new ArrayList<>();
    private final Map<String, Live> live = new HashMap<>();
    private final Map<String, ServerHeartbeatEvent> inbox = new ConcurrentHashMap<>();
    private final Set<String> economyInbox = ConcurrentHashMap.newKeySet();
    private final Map<String, Timestamp> departures = new HashMap<>();
    private final Map<String, Changed> changes = new java.util.LinkedHashMap<>();
    private Map<Mode, QueueStatus> queues = Map.of();
    private Map<Mode, Count> gameCounts = Map.of();
    private Set<String> runningMatches = Set.of();
    private int players;
    private long revision;
    private int directoryRevision;
    private boolean pollingKv;
    private boolean pollingQueues;
    private boolean loadedQueues;

    LobbyNetwork(LobbyPlugin plugin, LobbyBackend backend) {
        this.plugin = plugin;
        this.backend = backend;
    }

    void subscribe(Consumer<ServerLifecycleEvent> lifecycle, Consumer<PlayerAssignmentEvent> assignment) {
        for (String subject : List.of(us.jcedeno.nexus.client.tournaments.TournamentClient.EVENT_START,
                us.jcedeno.nexus.client.tournaments.TournamentClient.EVENT_END)) {
            subscriptions.add(backend.events().subscribe(subject, us.jcedeno.nexus.proto.v1.SeasonalEventTransition.parser(),
                event -> plugin.main(plugin.tournaments::pollSoon)));
        }
        subscriptions.add(backend.events().subscribe(SUBJECT_SERVER_HEARTBEAT_PREFIX + "*", ServerHeartbeatEvent.parser(),
            event -> inbox.merge(event.getServerId(), event, (old, latest) ->
                compare(old.getAt(), latest.getAt()) >= 0 ? old : latest)));
        subscriptions.add(backend.events().subscribe(SUBJECT_SERVER_LIFECYCLE, ServerLifecycleEvent.parser(),
            event -> plugin.main(() -> {
                String id = event.getServer().getId();
                Changed previous = changes.get(id);
                if (previous != null && compare(previous.event().getAt(), event.getAt()) > 0) return;
                changes.remove(id);
                if (changes.size() >= 1024) changes.remove(changes.keySet().iterator().next());
                changes.put(id, new Changed(event, ++directoryRevision));
                if (event.getServer().getPhase() != SERVER_PHASE_READY) {
                    departures.merge(id, event.getAt(), (a, b) -> compare(a, b) >= 0 ? a : b);
                    Live entry = live.get(id);
                    if (entry != null && compare(entry.event().getAt(), event.getAt()) <= 0) live.remove(id);
                    recount();
                }
                lifecycle.accept(event);
            })));
        subscriptions.add(backend.events().subscribe(SUBJECT_PLAYER_ASSIGN, PlayerAssignmentEvent.parser(),
            event -> plugin.main(() -> assignment.accept(event))));
        for (String subject : List.of(EconomyClient.WALLET_SUBJECT, EconomyClient.ENTITLEMENT_SUBJECT)) {
            subscriptions.add(backend.events().subscribe(subject, EconomyPlayerChangedEvent.parser(),
                event -> economyInbox.add(event.getPlayerUuid())));
        }
    }

    void poll() {
        if (!pollingQueues) {
            pollingQueues = true;
            backend.rpc().getQueues().whenComplete((response, error) -> plugin.main(() -> {
                pollingQueues = false;
                if (error == null) {
                    Map<Mode, QueueStatus> updated = new HashMap<>();
                    for (QueueStatus status : response.getQueuesList()) {
                        // The control plane may return one entry per regional fleet for the same mode.
                        updated.merge(new Mode(status.getGameType(), status.getMode()), status, (a, b) -> a.toBuilder()
                            .setPlayersQueued(a.getPlayersQueued() + b.getPlayersQueued())
                            .setPlayersInGame(a.getPlayersInGame() + b.getPlayersInGame())
                            .setOpenServers(a.getOpenServers() + b.getOpenServers()).build());
                    }
                    queues = Map.copyOf(updated);
                    loadedQueues = true;
                }
            }));
        }
        if (!pollingKv) {
            pollingKv = true;
            long before = revision;
            backend.events().allServerStatuses().whenComplete((snapshot, error) -> plugin.main(() -> {
                pollingKv = false;
                if (error != null) return;
                Set<String> keys = new HashSet<>();
                for (ServerHeartbeatEvent status : snapshot) {
                    keys.add(status.getServerId());
                    accept(status);
                }
                live.values().removeIf(entry -> entry.revision() <= before && !keys.contains(entry.event().getServerId()));
                long oldest = java.time.Instant.now().minusSeconds(120).getEpochSecond();
                departures.values().removeIf(time -> time.getSeconds() < oldest);
                recount();
            }));
        }
    }

    int players() { return players; }
    int directoryRevision() { return directoryRevision; }
    void invalidateDirectory() { directoryRevision++; }

    Set<String> drainEconomyChanges() {
        if (economyInbox.isEmpty()) return Set.of();
        Set<String> changed = new HashSet<>();
        for (String id : economyInbox) if (economyInbox.remove(id)) changed.add(id);
        return changed;
    }

    void applyHeartbeats() {
        boolean changed = false;
        for (ServerHeartbeatEvent status : inbox.values()) {
            if (inbox.remove(status.getServerId(), status)) changed |= accept(status);
        }
        if (changed) recount();
    }

    List<String> modes(LobbyUi.Game game) {
        if (backend.standalone() || !loadedQueues) return game.modes();
        var available = new java.util.LinkedHashSet<>(game.modes());
        queues.keySet().stream().filter(key -> key.game().equals(game.id())).map(Mode::mode).sorted().forEach(available::add);
        return available.stream().filter(mode -> queues.containsKey(new Mode(game.id(), mode))).toList();
    }

    Set<String> runningMatches() { return runningMatches; }

    Server server(Server initial, int since) {
        Changed changed = changes.get(initial.getId());
        if (changed == null || changed.revision() <= since) return present(initial);
        ServerLifecycleEvent event = changed.event();
        Server server = event.getChange().equals("deleted")
            ? event.getServer().toBuilder().setPhase(SERVER_PHASE_TERMINATED).build()
            : event.getServer();
        return present(server);
    }

    List<ServerHeartbeatEvent> lobbies() {
        return live.values().stream().map(Live::event).filter(event -> event.getKind() == ServerKind.SERVER_KIND_LOBBY)
            .sorted(java.util.Comparator.comparing(ServerHeartbeatEvent::getServerId)).toList();
    }

    Server present(Server server) {
        Live entry = live.get(server.getId());
        if (entry == null || server.getPhase() != SERVER_PHASE_READY) return server;
        InstanceHeartbeat heartbeat = entry.event().getHeartbeat();
        return server.toBuilder().setOnlinePlayers(heartbeat.getPlayersCount()).setMaxPlayers(heartbeat.getMaxPlayers())
            .setGameState(heartbeat.getGameState()).build();
    }

    QueueStatus queue(String game, String mode) {
        Mode key = new Mode(game, mode);
        QueueStatus status = queues.getOrDefault(key, QueueStatus.getDefaultInstance());
        Count count = gameCounts.get(key);
        if (count == null || backend.standalone()) return status;
        return status.toBuilder().setPlayersInGame(count.players()).setOpenServers(count.open()).build();
    }

    private boolean accept(ServerHeartbeatEvent event) {
        String id = event.getServerId();
        if (id.isBlank() || !event.hasHeartbeat()) return false;
        Timestamp departed = departures.get(id);
        if (departed != null && compare(departed, event.getAt()) >= 0) return false;
        Live existing = live.get(id);
        if (existing != null && compare(existing.event().getAt(), event.getAt()) >= 0) return false;
        live.put(id, new Live(event, ++revision));
        return true;
    }

    private void recount() {
        Set<String> online = new HashSet<>();
        Set<String> matches = new HashSet<>();
        Map<Mode, Count> newCounts = new HashMap<>();
        for (Live entry : live.values()) {
            ServerHeartbeatEvent event = entry.event();
            InstanceHeartbeat heartbeat = event.getHeartbeat();
            for (PlayerRef player : heartbeat.getPlayersList()) {
                if (!player.getUuid().isBlank()) online.add(player.getUuid());
            }
            if (event.getKind() != ServerKind.SERVER_KIND_MINIGAME) continue;
            boolean running = heartbeat.getGameState() == GAME_STATE_IN_GAME;
            if (running) matches.add(event.getServerId());
            String mode = heartbeat.getMetadataOrDefault("mode", "");
            String prefix = event.getGameType() + "-";
            if (mode.isBlank() && event.getFleet().startsWith(prefix)) mode = event.getFleet().substring(prefix.length());
            if (mode.isBlank()) continue;
            Count count = new Count(running ? heartbeat.getPlayersCount() : 0, !running && heartbeat.getOpenSlots() > 0 ? 1 : 0);
            newCounts.merge(new Mode(event.getGameType(), mode), count, Count::plus);
        }
        gameCounts = Map.copyOf(newCounts);
        runningMatches = Set.copyOf(matches);
        players = online.size();
    }

    private static int compare(Timestamp left, Timestamp right) {
        int seconds = Long.compare(left.getSeconds(), right.getSeconds());
        return seconds == 0 ? Integer.compare(left.getNanos(), right.getNanos()) : seconds;
    }

    @Override public void close() {
        for (Subscription subscription : subscriptions) subscription.close();
        subscriptions.clear();
    }
}
