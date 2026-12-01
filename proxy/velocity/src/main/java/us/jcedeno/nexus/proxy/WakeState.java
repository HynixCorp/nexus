package us.jcedeno.nexus.proxy;

import java.time.Duration;
import us.jcedeno.nexus.proto.v1.ServerPhase;

/** One player's pending wake, timed with a monotonic clock. READY can precede the lobby connection. */
record WakeState(String serverId, String name, String host, long start, Duration timeout, Duration estimate) {
    enum Step { WAIT, TRANSFER, RETRY }

    Step step(ServerPhase phase, boolean connected, long now) {
        if (now - start >= timeout.toNanos()) return Step.RETRY;
        return switch (phase) {
            case SERVER_PHASE_READY -> connected ? Step.TRANSFER : Step.WAIT;
            case SERVER_PHASE_FAILED, SERVER_PHASE_TERMINATED, SERVER_PHASE_STOPPING,
                    SERVER_PHASE_HIBERNATING, SERVER_PHASE_DRAINING -> Step.RETRY;
            default -> Step.WAIT;
        };
    }

    float progress(long now) {
        return (float) Math.clamp((double) (now - start) / estimate.toNanos(), 0.0, 0.95);
    }
}
