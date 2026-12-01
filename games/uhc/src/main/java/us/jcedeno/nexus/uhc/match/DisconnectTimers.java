package us.jcedeno.nexus.uhc.match;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Monotonic wall-clock disconnect deadlines, independent of server TPS. */
public final class DisconnectTimers {
    private final Map<UUID, Long> deadlines = new HashMap<>();

    /** Records when an offline participant becomes ineligible to reconnect. */
    public void disconnect(UUID player, long nowNanos, int graceSeconds) {
        restore(player, nowNanos, graceSeconds * 1_000_000_000L);
    }

    void restore(UUID player, long nowNanos, long remainingNanos) {
        deadlines.put(player, nowNanos + remainingNanos);
    }

    long remaining(UUID player, long nowNanos) {
        return Math.max(0, deadlines.getOrDefault(player, nowNanos) - nowNanos);
    }

    /** Removes a deadline after reconnect or elimination. */
    public void clear(UUID player) { deadlines.remove(player); }

    /** Whether a particular deadline has passed, including the boundary instant. */
    public boolean expired(UUID player, long nowNanos) {
        Long deadline = deadlines.get(player);
        return deadline != null && nowNanos - deadline >= 0;
    }

    /** Snapshots all expired players so elimination can safely mutate the timers. */
    public List<UUID> expired(long nowNanos) {
        return deadlines.keySet().stream().filter(player -> expired(player, nowNanos)).toList();
    }
}
