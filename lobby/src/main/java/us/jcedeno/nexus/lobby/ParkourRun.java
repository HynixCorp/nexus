package us.jcedeno.nexus.lobby;

import java.time.Duration;

/** Ordered checkpoints timed with a monotonic clock. */
final class ParkourRun {
    private final long startedAt;
    private final int finish;
    private int checkpoint;

    ParkourRun(long startedAt, int finish) {
        this.startedAt = startedAt;
        this.finish = finish;
    }

    int checkpoint() { return checkpoint; }

    boolean reach(int index) {
        if (index != checkpoint + 1 || index > finish) return false;
        checkpoint = index;
        return true;
    }

    boolean finished() { return checkpoint == finish; }

    Duration elapsed(long now) {
        return Duration.ofNanos(Math.max(0, now - startedAt));
    }
}
