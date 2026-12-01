package us.jcedeno.nexus.proxy;

import com.google.protobuf.Timestamp;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import io.nats.client.*;
import io.nats.client.api.KeyValueOperation;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.*;
import org.slf4j.Logger;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.proto.v1.PlayerLocation;
import us.jcedeno.nexus.proto.v1.PlayerRef;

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
        options = new Options.Builder().servers(Arrays.stream(settings.nats().split(",")).map(String::strip)
                .toArray(String[]::new)).maxReconnects(-1).connectionTimeout(Duration.ofSeconds(1)).build();
    }

    static PlayerRef ref(Player player) {
        return PlayerRef.newBuilder().setUuid(player.getUniqueId().toString()).setName(player.getUsername()).build();
    }

    static PlayerLocation current(Player player, String proxyId) {
        Instant now = Instant.now();
        return PlayerLocation.newBuilder().setPlayer(ref(player)).setProxyId(proxyId)
                .setAt(Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()))
                .setServerId(player.getCurrentServer().map(s -> s.getServerInfo().getName()).orElse("")).build();
    }

    private synchronized KeyValue bucket() throws IOException, InterruptedException {
        if (connection == null || connection.getStatus() == Connection.Status.CLOSED) {
            connection = Nats.connectReconnectOnConnect(options);
        }
        if (connection.getStatus() != Connection.Status.CONNECTED) throw new IOException("NATS is reconnecting");
        return connection.keyValue(NexusEvents.KV_PLAYERS);
    }

    void refresh(Player player) {
        if (!player.isActive()) return;
        Session session = sessions.computeIfAbsent(player, ignored -> new Session());
        io.execute(() -> {
            synchronized (session) {
                if (sessions.get(player) != session || !player.isActive() ||
                        proxy.getPlayer(player.getUniqueId()).orElse(null) != player) return;
                PlayerLocation location = current(player, proxyId);
                if (location.getServerId().isEmpty()) return;
                String key = location.getPlayer().getUuid();
                try {
                    var kv = bucket();
                    if (session.revision == 0) {
                        session.revision = kv.put(key, location.toByteArray());
                    } else {
                        var entry = kv.get(key);
                        if (entry == null || entry.getOperation() != KeyValueOperation.PUT) {
                            session.revision = kv.create(key, location.toByteArray());
                        } else if (entry.getRevision() == session.revision) {
                            session.revision = kv.update(key, location.toByteArray(), session.revision);
                        }
                    }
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
                if (session.revision == 0) return;
                try {
                    bucket().delete(id.toString(), session.revision);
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

    private static final class Session { long revision; }
}
