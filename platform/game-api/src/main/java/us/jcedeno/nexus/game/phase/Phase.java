package us.jcedeno.nexus.game.phase;

import java.util.List;
import org.bukkit.event.Listener;
import us.jcedeno.nexus.proto.v1.GameState;

/**
 * A step of the game state machine (waiting, countdown, grace, pvp, deathmatch, ending...).
 * Listeners returned by {@link #listeners()} are registered on enter and unregistered on exit, so
 * phase-specific rules never leak.
 */
public interface Phase {
    /** Stable id for logs/scoreboards, e.g. "waiting", "pvp", "deathmatch". */
    String id();

    /** GameState reported to the platform while this phase is active. */
    GameState gameState();

    default void onEnter() {}

    /** Called every tick (20/s) while active. {@code ticks} = ticks since enter. */
    default void onTick(long ticks) {}

    default void onExit() {}

    default List<Listener> listeners() { return List.of(); }
}
