package us.jcedeno.nexus.uhc.match;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class DisconnectTimersTest {
    @Test
    void expiresAtDeadlineAndCancelsAfterRecovery() {
        var timers = new DisconnectTimers();
        UUID player = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        long now = 4200;
        timers.disconnect(player, now, 5);
        timers.disconnect(other, now, 10);
        assertThat(timers.expired(player, now + 4_999_999_999L)).isFalse();
        assertThat(timers.expired(now + 5_000_000_000L)).containsExactly(player);
        timers.clear(player);
        assertThat(timers.expired(now + 10_000_000_000L)).containsExactly(other);
    }

    @Test
    void repeatedDisconnectReplacesDeadlineEvenAcrossNanoTimeOverflow() {
        var timers = new DisconnectTimers();
        UUID player = UUID.randomUUID();
        long start = Long.MAX_VALUE - 2_000_000_000L;
        timers.disconnect(player, start, 2);
        timers.disconnect(player, start + 1_000_000_000L, 3);
        assertThat(timers.expired(player, start + 2_000_000_000L)).isFalse();
        assertThat(timers.expired(player, start + 4_000_000_000L)).isTrue();
    }
}
