package us.jcedeno.nexus.proxy;

import com.google.protobuf.Timestamp;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import io.nats.client.*;
import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;
import org.slf4j.Logger;
import us.jcedeno.nexus.proto.v1.PlayerLocation;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proxy.bedrock.BedrockPlayers;

/** Serializes KV mutations per login and conditionally deletes that session's last written revision. */
final class PlayerLocations implements AutoCloseable {
    private final ProxyServer proxy;
    private final String proxyId;
    private final Logger log;
    private final ExecutorService io = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentMap<Player, Session> sessions = new ConcurrentHashMap<>();
    private final Options options;
    private Connection connection;

    PlayerLocations(ProxyServer proxy, ProxySettings settings, Logger log) {
        this.proxy = proxy;
        this.proxyId = settings.id();
        this.log = log;
        options = BrokerOptions.parse(settings.nats()).build();
    }

    static PlayerRef ref(Player player) {
        return PlayerRef.newBuilder().setUuid(player.getUniqueId().toString()).setName(player.getUsername()).build();
    }

    static PlayerLocation current(Player player, String proxyId) {
        Instant now = Instant.now();
        return PlayerLocation.newBuilder().setPlayer(ref(player)).setProxyId(proxyId)
                .setBedrock(BedrockPlayers.isBedrock(player))
                .setAt(Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()))
                .setServerId(player.getCurrentServer().map(s -> s.getServerInfo().getName()).orElse("")).build();
    }

    private synchronized Connection connected() throws IOException, InterruptedException {
        if (connection == null || connection.getStatus() == Connection.Status.CLOSED) {
            connection = Nats.connectReconnectOnConnect(options);
        }
        if (connection.getStatus() != Connection.Status.CONNECTED) throw new IOException("NATS is reconnecting");
        return connection;
    }

    void login(Player player) {
        sessions.put(player, new Session());
        refresh(player);
    }

    void refresh(Player player) {
        if (!player.isActive()) return;
        Session session = sessions.get(player);
        if (session == null) return;
        io.execute(() -> {
            synchronized (session) {
                if (session.superseded || sessions.get(player) != session || !player.isActive() ||
                        proxy.getPlayer(player.getUniqueId()).orElse(null) != player) return;
                PlayerLocation location = session.stamp(current(player, proxyId));
                String key = location.getPlayer().getUuid();
                try {
                    session.superseded = !LocationStore.write(connected(), location, false);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    log.debug("Location refresh failed for {}", key, e);
                }
            }
        });
    }

    void disconnect(Player player) {
        Session session = sessions.remove(player);
        if (session == null) return;
        UUID id = player.getUniqueId();
        io.execute(() -> {
            synchronized (session) {
                if (session.superseded) return;
                try {
                    LocationStore.write(connected(), session.stamp(current(player, proxyId)), true);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    log.debug("Conditional location cleanup skipped for {}", id, e);
                }
            }
        });
    }

    @Override public void close() {
        sessions.keySet().forEach(this::disconnect);
        io.shutdown();
        try {
            if (!io.awaitTermination(3, TimeUnit.SECONDS)) io.shutdownNow();
            synchronized (this) { if (connection != null) connection.close(); }
        } catch (InterruptedException e) {
            io.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private static final class Session {
        final Instant started = Instant.now();
        final String id = UUID.randomUUID().toString();
        boolean superseded;

        PlayerLocation stamp(PlayerLocation location) {
            return location.toBuilder().setSessionId(id).setSessionStartedAt(Timestamp.newBuilder()
                    .setSeconds(started.getEpochSecond()).setNanos(started.getNano())).build();
        }
    }
}
