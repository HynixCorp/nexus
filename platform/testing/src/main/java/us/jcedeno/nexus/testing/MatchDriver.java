package us.jcedeno.nexus.testing;

import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.proto.v1.GameState;

/** Drives a real session through its Bukkit join events and scheduled phase ticks. */
public record MatchDriver(ServerMock server, GameSession session) {
    /** Adds a player through Bukkit, including the normal join event. */
    public PlayerMock join(String name) { return server.addPlayer(name); }

    /** Advances the Paper scheduler by the given number of ticks. */
    public void tick(long ticks) { server.getScheduler().performTicks(ticks); }

    /** Advances until the given phase ID is reached, failing if the tick budget is exceeded. */
    public void awaitPhase(String phase, int limit) {
        for (int i = 0; i < limit && !session.currentPhase().id().equals(phase); i++) tick(1);
        if (!session.currentPhase().id().equals(phase))
            throw new AssertionError("Expected phase " + phase + " but was " + session.currentPhase().id());
    }

    /** Checks the current platform-facing game state. */
    public void expectState(GameState expected) {
        if (session.state() != expected) throw new AssertionError("Expected " + expected + " but was " + session.state());
    }
}
