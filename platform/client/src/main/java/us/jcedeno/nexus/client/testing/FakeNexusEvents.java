package us.jcedeno.nexus.client.testing;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.proto.v1.PlayerLocation;
import us.jcedeno.nexus.proto.v1.ServerHeartbeatEvent;

/**
 * In-process event bus and live state for local development and deterministic tests.
 * Subscribers run synchronously on the publishing thread.
 */
public final class FakeNexusEvents implements NexusEvents {
    private static final Logger LOGGER = Logger.getLogger(FakeNexusEvents.class.getName());
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, PlayerLocation> locations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ServerHeartbeatEvent> statuses = new ConcurrentHashMap<>();
    private volatile boolean closed;

    /** Seeds online lobby and game instances alongside the fake control-plane fixtures. */
    public FakeNexusEvents() {
        DevFixtures.servers().forEach(server -> DevFixtures.heartbeat(server).ifPresent(this::putServerStatus));
    }

    @Override
    public void publish(String subject, Message message) {
        checkOpen();
        if (message instanceof ServerHeartbeatEvent status && subject.equals(SUBJECT_SERVER_HEARTBEAT_PREFIX + status.getServerId())) {
            putServerStatus(status);
        }
        byte[] data = message.toByteArray();
        for (Listener listener : listeners) {
            if (matches(listener.subject(), subject)) {
                listener.handler().accept(data);
            }
        }
    }

    @Override
    public <M extends Message> Subscription subscribe(String subject, Parser<M> parser, Consumer<M> handler) {
        checkOpen();
        Listener listener = new Listener(subject, bytes -> {
            try {
                handler.accept(parser.parseFrom(bytes));
            } catch (InvalidProtocolBufferException | RuntimeException e) {
                LOGGER.log(Level.WARNING, "Fake NATS handler failed for " + subject, e);
            }
        });
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    /** Replaces the cached heartbeat for a dev server. */
    public void putServerStatus(ServerHeartbeatEvent status) {
        checkOpen();
        statuses.put(status.getServerId(), status);
    }

    /** Removes a stopped dev server from the live state. */
    public void removeServerStatus(String serverId) {
        statuses.remove(serverId);
    }

    @Override
    public Optional<ServerHeartbeatEvent> serverStatus(String serverId) {
        return Optional.ofNullable(statuses.get(serverId));
    }

    @Override
    public CompletableFuture<List<ServerHeartbeatEvent>> allServerStatuses() {
        return CompletableFuture.completedFuture(List.copyOf(statuses.values()));
    }

    @Override
    public void putPlayerLocation(PlayerLocation location) {
        checkOpen();
        locations.put(location.getPlayer().getUuid(), location);
    }

    @Override
    public Optional<PlayerLocation> playerLocation(String uuid) {
        return Optional.ofNullable(locations.get(uuid));
    }

    @Override
    public void close() {
        closed = true;
        listeners.clear();
        locations.clear();
        statuses.clear();
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("Fake event bus is closed");
        }
    }

    private static boolean matches(String filter, String subject) {
        String[] pattern = filter.split("\\.");
        String[] tokens = subject.split("\\.");
        for (int i = 0; i < pattern.length; i++) {
            if (i == tokens.length) return false;
            if (pattern[i].equals(">")) return i == pattern.length - 1;
            if (!pattern[i].equals("*") && !pattern[i].equals(tokens[i])) return false;
        }
        return pattern.length == tokens.length;
    }

    private record Listener(String subject, Consumer<byte[]> handler) {}
}
