package us.jcedeno.nexus.hungergames;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class MatchClockTest {
    @Test void refillEpochChangesOnlyAtEachDeadline() {
        var clock = new MatchClock(4);
        for (int second = 0; second <= 12; second++) {
            assertThat(clock.elapsed()).isEqualTo(second);
            assertThat(clock.generation()).isEqualTo(second / 4);
            assertThat(clock.untilRefill()).isEqualTo(4 - second % 4);
            assertThat(clock.refillDue()).isEqualTo(second == 4 || second == 8 || second == 12);
            clock.advance();
        }
    }

    @Test void deathmatchStartsOnEitherInclusiveBoundary() {
        var clock = new MatchClock(10);
        clock.advance();
        assertThat(clock.deathmatchDue(5, 4, 2)).isFalse();
        assertThat(clock.deathmatchDue(4, 4, 2)).isTrue();
        clock.advance();
        assertThat(clock.deathmatchDue(5, 4, 2)).isTrue();
    }
}
