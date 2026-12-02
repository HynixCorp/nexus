package us.jcedeno.nexus.core.status;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.MatchResult;
import us.jcedeno.nexus.proto.v1.SessionResult;

/**
 * Live status reported to the platform. nexus-core sends a heartbeat every 5 seconds containing the
 * online players plus whatever the running game set here. Thread-safe.
 */
public interface ServerStatus {
    void gameState(GameState state);
    GameState gameState();

    /** Slots players may currently join (defaults to maxPlayers - online). */
    void openSlots(int slots);

    /** Free-form metadata shown in the lobby browser, e.g. ("map", "Classic"), ("mode", "duos"). */
    void metadata(String key, String value);

    CompletableFuture<Void> reportMatchResult(MatchResult result);

    /** Relays the immutable result of a completed session window. */
    default CompletableFuture<Void> reportSessionResult(SessionResult result) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("Session reporting is unavailable"));
    }

    /** Ask the platform to recycle this server (ephemeral) after the given delay. */
    CompletableFuture<Void> requestShutdown(String reason, Duration delay);

    /** True once the platform asked this server to drain (stop accepting new games). */
    boolean drainRequested();
}
