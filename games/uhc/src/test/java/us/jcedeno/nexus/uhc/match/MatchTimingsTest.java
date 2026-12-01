package us.jcedeno.nexus.uhc.match;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

class MatchTimingsTest {
    @Test void keepsAFixedWindowAndForgetsItOnReset() {
        var timings = new MatchTimings();
        assertThat(timings.meanMillis()).isZero();
        timings.add(9_000_000);
        for (int i = 0; i < 1200; i++) timings.add(1_000_000);

        assertThat(timings.meanMillis()).isCloseTo(1.0, within(1e-9));
        assertThat(timings.maxMillis()).isCloseTo(1.0, within(1e-9));

        timings.add(4_000_000);
        assertThat(timings.maxMillis()).isCloseTo(4.0, within(1e-9));
        timings.reset();
        assertThat(timings.meanMillis()).isZero();
        assertThat(timings.maxMillis()).isZero();
        timings.add(2_000_000);
        assertThat(timings.meanMillis()).isCloseTo(2.0, within(1e-9));
    }
}
