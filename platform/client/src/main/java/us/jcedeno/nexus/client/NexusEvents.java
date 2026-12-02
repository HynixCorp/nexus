package us.jcedeno.nexus.client;

import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import us.jcedeno.nexus.proto.v1.PlayerLocation;
import us.jcedeno.nexus.proto.v1.ServerHeartbeatEvent;

/** NATS event bus for the subjects/buckets documented in events.proto. Handlers run on NATS threads. */
public interface NexusEvents extends AutoCloseable {
    String SUBJECT_SERVER_LIFECYCLE = "nexus.server.lifecycle";
    String SUBJECT_SERVER_HEARTBEAT_PREFIX = "nexus.server.heartbeat.";
    String SUBJECT_PLAYER_ASSIGN = "nexus.player.assign";
    String SUBJECT_PLAYER_MESSAGE = "nexus.player.message";
    /** PlayerRolesEvent after a player's network roles change. */
    String SUBJECT_PLAYER_ROLES = "nexus.player.roles";
    String SUBJECT_BROADCAST = "nexus.broadcast";
    String SUBJECT_PARTY_PREFIX = "nexus.party.";
    String SUBJECT_MATCH_RESULT = "nexus.match.result";
    String KV_SERVERS = "nexus_servers";
    String KV_PLAYERS = "nexus_players";

    void publish(String subject, Message message);

    /** Registers a handler and returns a handle for awaiting its initial readiness or unsubscribing. */
    <M extends Message> Subscription subscribe(String subject, Parser<M> parser, Consumer<M> handler);

    Optional<ServerHeartbeatEvent> serverStatus(String serverId);

    /** Snapshot of all live servers from the nexus_servers KV bucket. */
    CompletableFuture<java.util.List<ServerHeartbeatEvent>> allServerStatuses();

    /** Updates the player-location bucket. Network implementations perform I/O on the calling thread. */
    void putPlayerLocation(PlayerLocation location);

    /** Reads the player-location bucket. Network implementations perform I/O on the calling thread. */
    Optional<PlayerLocation> playerLocation(String uuid);

    @Override
    void close();

    interface Subscription extends AutoCloseable {
        /**
         * Completes after initial registration. The NATS implementation waits for a broker round trip and
         * cancels pending readiness if the subscription or bus closes. Readiness is a one-time signal:
         * NATS automatically resubscribes after a reconnect, and core NATS messages can be lost while disconnected.
         * Synchronous implementations are ready as soon as they return the handle.
         */
        default CompletableFuture<Void> ready() {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        void close();
    }
}
