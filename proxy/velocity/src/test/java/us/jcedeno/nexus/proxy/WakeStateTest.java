package us.jcedeno.nexus.proxy;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static us.jcedeno.nexus.proto.v1.ServerPhase.*;
import static us.jcedeno.nexus.proxy.WakeState.Step.*;

class WakeStateTest {
    private final WakeState wake = new WakeState("a", "A", "a.play.example", 0,
            Duration.ofSeconds(60), Duration.ofSeconds(10));

    @Test void readyBeforeInitialLobbyConnectionDoesNotLoseTheTransfer() {
        assertThat(wake.step(SERVER_PHASE_READY, false, 1)).isEqualTo(WAIT);
        assertThat(wake.step(SERVER_PHASE_READY, true, 2)).isEqualTo(TRANSFER);
    }

    @Test void progressIsBoundedUntilReadyAndTerminalStatesPromptRetry() {
        assertThat(wake.progress(Duration.ofSeconds(5).toNanos())).isEqualTo(0.5f);
        assertThat(wake.progress(Duration.ofSeconds(50).toNanos())).isEqualTo(0.95f);
        assertThat(wake.step(SERVER_PHASE_STARTING, true, Duration.ofSeconds(59).toNanos())).isEqualTo(WAIT);
        assertThat(wake.step(SERVER_PHASE_STARTING, true, Duration.ofSeconds(60).toNanos())).isEqualTo(RETRY);
        assertThat(wake.step(SERVER_PHASE_FAILED, true, 0)).isEqualTo(RETRY);
        assertThat(wake.step(SERVER_PHASE_TERMINATED, true, 0)).isEqualTo(RETRY);
    }
}
