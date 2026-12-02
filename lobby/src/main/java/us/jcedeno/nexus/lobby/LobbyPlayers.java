package us.jcedeno.nexus.lobby;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.proto.v1.*;

/** Per-connection player state and party-aware matchmaking. */
final class LobbyPlayers {
    static final class Session {
        final QueueState queue = new QueueState();
        PlayerProfile profile;
        boolean mutation;
        EconomyWallet wallet;
        EconomyEntitlements entitlements;
        ProgressionProfile progression;
        int economyRevision;
        long nextWalletPoll;
        boolean pollingTicket;
        long nextTicketPoll;
        Instant linkExpiresAt;
    }

    private record JoinResult(List<PlayerRef> players, EnqueueResponse response) {}

    private final LobbyPlugin plugin;
    private final Map<UUID, Session> sessions = new LinkedHashMap<>();

    LobbyPlayers(LobbyPlugin plugin) {
        this.plugin = plugin;
    }

    Session session(Player player) { return sessions.get(player.getUniqueId()); }

    void join(Player player) {
        Session session = new Session();
        sessions.put(player.getUniqueId(), session);
        // Only the production proxy owns the real login upsert.
        if (plugin.backend.standalone()) {
            plugin.backend.rpc().touchProfile(TouchProfileRequest.newBuilder().setPlayer(ref(player))
                .setLocale(player.locale().toLanguageTag()).build());
        }
        refreshProfile(player);
        syncTicket(player, session);
        syncWallet(player, session, System.nanoTime());
    }

    void quit(Player player) {
        sessions.remove(player.getUniqueId());
    }

    void refreshProfile(Player player) {
        plugin.receive(player, plugin.backend.rpc().getProfile(id(player)), profile -> {
            session(player).profile = profile;
        }, ignored -> {});
    }

    void poll() {
        long now = System.nanoTime();
        for (Player player : Bukkit.getOnlinePlayers()) {
            Session session = session(player);
            if (session == null) continue;
            if (now >= session.nextTicketPoll) syncTicket(player, session);
            if (now >= session.nextWalletPoll) syncWallet(player, session, now);
        }
    }

    void enqueue(Player player, String game, String mode) {
        Session session = session(player);
        if (session == null || !session.queue.join()) {
            plugin.ui.say(player, "queue.busy");
            return;
        }
        plugin.transfers.cancel(player, false);
        PlayerRef leader = ref(player);
        String preferredRegion = plugin.getConfig().getString("matchmaking-region", "");
        var future = plugin.backend.standalone() ? legacyEnqueue(leader, game, mode, preferredRegion)
            : plugin.social.enqueue(leader.getUuid(), game, mode, preferredRegion)
                .thenApply(result -> new JoinResult(List.of(leader), result))
                .exceptionallyCompose(error -> SocialMenus.unimplemented(error) ? legacyEnqueue(leader, game, mode, preferredRegion)
                    : java.util.concurrent.CompletableFuture.failedFuture(error));
        future.whenComplete((result, error) -> plugin.main(() -> {
            if (error == null) {
                GetTicketResponse ticket = GetTicketResponse.newBuilder().setGameType(game).setMode(mode)
                    .setPosition(result.response().getPosition()).setTicketId(result.response().getTicketId()).build();
                if (session(player) == session) {
                    session.queue.joined(ticket);
                    if (session.queue.phase() == QueueState.Phase.QUEUED) {
                        int eta = result.response().getEstimatedWaitSeconds();
                        plugin.ui.say(player, eta > 0 ? "queue.joined-eta" : "queue.joined",
                            "game", plugin.ui.gameName(game), "mode", LobbyUi.label(mode),
                            "position", String.valueOf(ticket.getPosition()), "wait", String.valueOf(eta));
                        plugin.ui.sound(player, "success");
                        plugin.world.hotbar(player);
                    }
                }
                for (PlayerRef member : result.players()) {
                    if (member.getUuid().equals(leader.getUuid())) continue;
                    Player online = online(member.getUuid());
                    Session follower = online == null ? null : session(online);
                    if (follower != null) syncTicket(online, follower);
                }
                plugin.network.poll();
            } else if (session(player) == session) {
                session.queue.joined(GetTicketResponse.getDefaultInstance());
                var cause = LobbyPlugin.cause(error);
                if (cause instanceof LeaderRequired || cause instanceof us.jcedeno.nexus.client.NexusRpcException rpc
                    && rpc.code().equals("permission_denied") && "only the party leader can queue".equals(rpc.getMessage())) {
                    plugin.ui.say(player, "queue.leader");
                } else {
                    plugin.error(player, error);
                    syncTicket(player, session);
                }
            }
        }));
    }

    private java.util.concurrent.CompletableFuture<JoinResult> legacyEnqueue(PlayerRef leader, String game, String mode, String preferredRegion) {
        return plugin.backend.rpc().getParty(leader.getUuid()).thenCompose(party -> {
            if (party.hasLeader() && !party.getLeader().getUuid().equals(leader.getUuid())) {
                return java.util.concurrent.CompletableFuture.<JoinResult>failedFuture(new LeaderRequired());
            }
            var members = new LinkedHashMap<String, PlayerRef>();
            members.put(leader.getUuid(), leader);
            party.getMembersList().stream().filter(member -> !member.getUuid().isBlank())
                .forEach(member -> members.putIfAbsent(member.getUuid(), member));
            List<PlayerRef> roster = List.copyOf(members.values());
            return plugin.backend.rpc().enqueue(EnqueueRequest.newBuilder().addAllPlayers(roster)
                .setGameType(game).setMode(mode).setRegion(preferredRegion).build())
                .thenApply(result -> new JoinResult(roster, result));
        });
    }

    private void syncWallet(Player player, Session session, long now) {
        long seconds = Math.max(10, plugin.getConfig().getLong("refresh.wallet-seconds", 45));
        // Stagger sessions that join together after a lobby restart.
        if (session.nextWalletPoll == 0) seconds += Math.floorMod(player.getUniqueId().hashCode(), 10);
        session.nextWalletPoll = now + java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds);
        plugin.store.refresh(player);
    }

    void dequeue(Player player) {
        Session session = session(player);
        if (session == null || !session.queue.leave()) return;
        plugin.receive(player, plugin.backend.rpc().dequeue(id(player)), ignored -> {
            session.queue.left(true);
            plugin.ui.say(player, "queue.left");
            plugin.world.hotbar(player);
            plugin.network.poll();
        }, error -> {
            session.queue.left(false);
            plugin.error(player, error);
            syncTicket(player, session);
        });
    }

    void economyChanged(java.util.Set<String> changed) {
        for (String id : changed) {
            Player player = online(id);
            if (player == null || session(player) == null) continue;
            plugin.store.refresh(player);
            plugin.progression.refreshPass(id);
        }
    }

    void assignment(PlayerAssignmentEvent event) {
        for (PlayerRef ref : event.getPlayersList()) {
            Player player = online(ref.getUuid());
            Session session = player == null ? null : session(player);
            if (session == null) continue;
            session.queue.assigned(event.getTicketId());
            plugin.transfers.cancel(player, false);
            plugin.world.hotbar(player);
        }
        plugin.network.poll();
    }

    ComponentLine queueLine(Player player) {
        Session session = session(player);
        if (session == null) return new ComponentLine("queue.idle");
        QueueState queue = session.queue;
        return switch (queue.phase()) {
            case IDLE -> new ComponentLine("queue.idle");
            case JOINING -> new ComponentLine("queue.joining");
            case LEAVING -> new ComponentLine("queue.leaving");
            case QUEUED -> new ComponentLine("queue.active", "game", plugin.ui.gameName(queue.ticket().getGameType()),
                "mode", LobbyUi.label(queue.ticket().getMode()), "position", Integer.toString(queue.ticket().getPosition()));
        };
    }

    record ComponentLine(String key, String... arguments) {}

    private void syncTicket(Player player, Session session) {
        if (session.pollingTicket || session.queue.phase() == QueueState.Phase.JOINING
            || session.queue.phase() == QueueState.Phase.LEAVING) return;
        session.pollingTicket = true;
        long seconds = Math.max(2, plugin.getConfig().getLong("refresh.ticket-seconds", 5));
        session.nextTicketPoll = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds);
        long revision = session.queue.revision();
        plugin.receive(player, plugin.backend.rpc().getTicket(id(player)), ticket -> {
            session.pollingTicket = false;
            QueueState.Phase before = session.queue.phase();
            session.queue.sync(revision, ticket);
            if (before != session.queue.phase()) {
                if (session.queue.phase() == QueueState.Phase.QUEUED) plugin.transfers.cancel(player, false);
                plugin.world.hotbar(player);
            }
        }, error -> session.pollingTicket = false);
    }

    static PlayerRef ref(Player player) {
        return PlayerRef.newBuilder().setUuid(id(player)).setName(player.getName()).build();
    }

    static String id(Player player) { return player.getUniqueId().toString(); }

    static Player online(String id) {
        try {
            return Bukkit.getPlayer(UUID.fromString(id));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static final class LeaderRequired extends RuntimeException {}
}
