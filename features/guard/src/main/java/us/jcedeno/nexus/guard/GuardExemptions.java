package us.jcedeno.nexus.guard;

import java.util.UUID;

/** Bukkit service for game-issued grace periods. Invoke on the Paper thread before applying a mutator. */
public interface GuardExemptions {
    /** Suppresses all checks and discards partial observation windows for an online player. */
    void exempt(UUID player, int ticks);
}
