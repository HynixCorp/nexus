package us.jcedeno.nexus.tntgames;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Tracks planar displacement so head turns, jumps and tiny corrections do not reset the timer. */
final class Camping {
    private record Anchor(double x, double z, long tick) {}

    private final long allowance;
    private final Map<UUID, Anchor> anchors = new HashMap<>();

    Camping(long allowance) {
        this.allowance = allowance;
    }

    boolean overdue(UUID id, double x, double z, long tick) {
        var anchor = anchors.get(id);
        if (anchor == null || Math.hypot(x - anchor.x(), z - anchor.z()) >= 0.75) {
            reset(id, x, z, tick);
            return false;
        }
        return tick - anchor.tick() >= allowance;
    }

    void reset(UUID id, double x, double z, long tick) {
        anchors.put(id, new Anchor(x, z, tick));
    }
}
