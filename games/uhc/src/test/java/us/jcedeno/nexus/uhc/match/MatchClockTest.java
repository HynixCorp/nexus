package us.jcedeno.nexus.uhc.match;

import static org.assertj.core.api.Assertions.assertThat;
import static us.jcedeno.nexus.uhc.match.MatchClock.Type.*;

import java.util.Map;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.uhc.config.SettingsFixtures;
import us.jcedeno.nexus.uhc.match.MatchClock.Milestone;

class MatchClockTest {
    @Test
    void firesMilestonesOnceAndPreservesTieOrderWhenTicksSkip() {
        var clock = new MatchClock(SettingsFixtures.rules(Map.of(
                "uhc.final-heal-seconds", "0", "uhc.pvp-seconds", "10",
                "uhc.border-schedule", "15:250:4", "uhc.meetup-seconds", "20",
                "uhc.border-final-shrink-seconds", "2", "uhc.nether-close-seconds", "15",
                "uhc.deathmatch-seconds", "22", "uhc.match-limit-seconds", "50")));

        assertThat(clock.advance(0)).extracting(Milestone::type).containsExactly(FINAL_HEAL);
        assertThat(clock.advance(199)).isEmpty();
        assertThat(clock.remaining(10)).isEqualTo(1);
        assertThat(clock.advance(20 * 22)).extracting(Milestone::type)
                .containsExactly(PVP, NETHER_CLOSE, BORDER, BORDER, MEETUP, DEATHMATCH);
        assertThat(clock.advance(20 * 22)).isEmpty();
        assertThat(clock.advance(18)).isEmpty();
        assertThat(clock.elapsed()).isEqualTo(22);
        assertThat(clock.advance(20 * 51)).extracting(Milestone::type).containsExactly(TIME_LIMIT);
    }

    @Test
    void skipsDisabledMilestones() {
        var clock = new MatchClock(SettingsFixtures.rules(Map.of(
                "uhc.final-heal-seconds", "-1", "uhc.nether", "false", "uhc.deathmatch-seconds", "-1")));
        assertThat(clock.advance(100_000)).extracting(Milestone::type)
                .containsExactly(PVP, BORDER, BORDER, BORDER, MEETUP, TIME_LIMIT);
    }
}
