package us.jcedeno.nexus.uhc.scenario.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static us.jcedeno.nexus.uhc.config.Rule.*;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import us.jcedeno.nexus.uhc.config.SettingsFixtures;
import us.jcedeno.nexus.uhc.config.UhcSettings.BorderStep;

class UhcRunTest {
    @Test void halvesTheBundledScheduleAndClosesTheNether() {
        var run = UhcRun.accelerated(SettingsFixtures.rules(Map.of()), 50, false);

        assertThat(run.number(FINAL_HEAL)).isEqualTo(300);
        assertThat(run.number(PVP)).isEqualTo(600);
        assertThat(run.number(MEETUP)).isEqualTo(1500);
        assertThat(run.number(DEADLINE)).isEqualTo(2250);
        assertThat(run.number(LATE_JOIN)).isEqualTo(300);
        assertThat(run.number(DEATHMATCH)).isEqualTo(-1);
        assertThat(run.enabled(NETHER)).isFalse();
        assertThat(run.borderSteps()).containsExactly(new BorderStep(900, 1000, 150), new BorderStep(1200, 500, 150),
                new BorderStep(1500, 100, 45));
    }

    @ParameterizedTest
    @ValueSource(ints = {10, 33, 50, 99, 100})
    void everyPaceKeepsAValidScheduleWithDeathmatchAndTightBorderSteps(int percent) {
        var base = SettingsFixtures.rules(Map.of(
                "uhc.pvp-seconds", "7", "uhc.final-heal-seconds", "3", "uhc.meetup-seconds", "31",
                "uhc.border-schedule", "9:1500:5,14:900:3,17:600:14", "uhc.border-final-shrink-seconds", "11",
                "uhc.deathmatch-seconds", "42", "uhc.match-limit-seconds", "43", "uhc.nether-close-seconds", "-1"));

        var run = UhcRun.accelerated(base, percent, true);

        assertThat(run.number(PVP)).isLessThanOrEqualTo(run.number(MEETUP));
        assertThat(run.number(MEETUP) + run.number(BORDER_SPEED)).isLessThanOrEqualTo(run.number(DEATHMATCH));
        assertThat(run.number(DEATHMATCH)).isLessThan(run.number(DEADLINE));
        assertThat(run.number(NETHER_CLOSE)).isEqualTo(-1);
        assertThat(run.enabled(NETHER)).isTrue();
        assertThat(run.borderSteps().getLast().diameter()).isEqualTo(base.number(BORDER_FINAL));
    }

    @Test void packIsLobbyOnlyAndNamesRegisteredRules() {
        var run = new UhcRun();
        var ids = BuiltinScenarios.all().stream().map(scenario -> scenario.id()).toList();
        assertThat(run.lobbyOnly()).isTrue();
        assertThat(ids).containsAll(run.includes());
    }
}
