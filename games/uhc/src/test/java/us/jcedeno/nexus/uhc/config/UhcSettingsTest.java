package us.jcedeno.nexus.uhc.config;

import static org.assertj.core.api.Assertions.*;
import static us.jcedeno.nexus.uhc.config.Rule.*;

import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.uhc.config.UhcSettings.BorderStep;
import us.jcedeno.nexus.uhc.config.UhcSettings.TeamMode;

class UhcSettingsTest {
    @Test
    void appliesModeThenExplicitCustomRulesAndPlatformCapacity() {
        var rules = UhcSettings.load(SettingsFixtures.yaml(), Map.of(
                "game.mode", "teams-10",
                "uhc.team-mode", "CHOSEN",
                "uhc.apple-rate", "15",
                "uhc.natural-regeneration", "TRUE",
                "uhc.seed", "-25"), 30, warning -> { throw new AssertionError(warning); });

        assertThat(rules.teamMode()).isEqualTo(TeamMode.CHOSEN);
        assertThat(rules.teamSize()).isEqualTo(10);
        assertThat(rules.maxPlayers()).isEqualTo(30);
        assertThat(rules.number(APPLES)).isEqualTo(15);
        assertThat(rules.enabled(NATURAL_REGEN)).isTrue();
        assertThat(rules.worldSeed()).isEqualTo(-25);
    }

    @Test
    void keepsAnExplicitSmallRosterOverride() {
        var rules = SettingsFixtures.rules(Map.of("uhc.max-players", "2"));
        assertThat(rules.maxPlayers()).isEqualTo(2);
        assertThat(rules.number(MIN_PLAYERS)).isEqualTo(2);
    }

    @Test
    void managedPublicAutostartCanBeOverriddenAndOnePlayerIsSupported() {
        var official = UhcSettings.load(SettingsFixtures.yaml(), Map.of(), 100, true, warning -> { throw new AssertionError(warning); });
        assertThat(official.enabled(AUTO_START)).isTrue();
        assertThat(official.number(MIN_PLAYERS)).isEqualTo(4);
        var manual = UhcSettings.load(SettingsFixtures.yaml(), Map.of("uhc.auto-start", "false", "uhc.min-players", "1"),
                100, true, warning -> { throw new AssertionError(warning); });
        assertThat(manual.enabled(AUTO_START)).isFalse();
        assertThat(manual.number(MIN_PLAYERS)).isEqualTo(1);
    }

    @Test
    void appliesInterdependentPresetSettingsInOneValidation() {
        var rules = SettingsFixtures.rules(Map.of());
        assertThatIllegalArgumentException().isThrownBy(() -> rules.edit(BORDER_START, "100"));
        var updated = rules.edit(Map.of(BORDER_START, "100", BORDER_SCHEDULE, "", BORDER_FINAL, "20",
                FINAL_HEAL, "-1", PVP, "2", MEETUP, "10", BORDER_SPEED, "3", DEADLINE, "20"));
        assertThat(updated.borderSteps()).containsExactly(new BorderStep(10, 20, 3));
        assertThat(rules.number(BORDER_START)).isEqualTo(2000);
    }

    @Test
    void rejectsInvalidValuesWithoutDiscardingIndependentOverrides() {
        var warnings = new ArrayList<String>();
        var rules = UhcSettings.load(SettingsFixtures.yaml(), Map.of(
                "uhc.flint-rate", "110", "uhc.nether", "maybe", "uhc.apple-rate", "15"), 100, warnings::add);

        assertThat(warnings).hasSize(2);
        assertThat(rules.number(FLINT)).isEqualTo(40);
        assertThat(rules.enabled(NETHER)).isTrue();
        assertThat(rules.number(APPLES)).isEqualTo(15);
    }

    @Test
    void validatesOrderedBorderTransitionsAndFinalShrink() {
        var rules = SettingsFixtures.rules(Map.of(
                "uhc.border-start-size", "800",
                "uhc.border-schedule", "1500:400:20, 2000:200:30",
                "uhc.border-final-size", "120",
                "uhc.border-final-shrink-seconds", "45"));
        assertThat(rules.borderSteps()).containsExactly(
                new BorderStep(1500, 400, 20), new BorderStep(2000, 200, 30), new BorderStep(3000, 120, 45));
        assertThatIllegalArgumentException().isThrownBy(() -> rules.edit(BORDER_SCHEDULE, "1500:400:600,2000:200:30"));
        assertThatIllegalArgumentException().isThrownBy(() -> rules.edit(BORDER_SCHEDULE, "1500:900:20"));
        assertThatIllegalArgumentException().isThrownBy(() -> rules.edit(BORDER_FINAL, "201"));
        assertThatIllegalArgumentException().isThrownBy(() -> rules.edit(DEATHMATCH, "3044"));
        assertThat(rules.edit(DEATHMATCH, "3045").number(DEATHMATCH)).isEqualTo(3045);
    }

    @Test
    void acceptsATinyArenaBorderThatStillFitsTheCenterClearing() {
        var rules = SettingsFixtures.rules(Map.of("uhc.border-start-size", "48", "uhc.border-schedule", "",
                "uhc.border-final-size", "20"));
        assertThat(rules.number(BORDER_START)).isEqualTo(48);
        assertThatIllegalArgumentException().isThrownBy(() -> rules.edit(BORDER_START, "31"));
        assertThatIllegalArgumentException().isThrownBy(() -> rules.edit(CENTER_RADIUS, "22"));
    }

    @Test
    void cachedValuesFollowEditsAndTextRulesAreNotNumbers() {
        var rules = SettingsFixtures.rules(Map.of());
        var edited = rules.edit(Map.of(TEAM_MODE, "red-vs-blue", HORSES, "true", APPLES, "7"));
        assertThat(edited.teamMode()).isEqualTo(TeamMode.RED_VS_BLUE);
        assertThat(edited.enabled(HORSES)).isTrue();
        assertThat(edited.number(APPLES)).isEqualTo(7);
        assertThat(rules.teamMode()).isEqualTo(TeamMode.FFA);
        assertThat(rules.enabled(HORSES)).isFalse();
        assertThat(rules.number(APPLES)).isEqualTo(2);
        assertThat(rules.enabled(APPLES)).isFalse();
        assertThatThrownBy(() -> rules.number(BORDER_SCHEDULE)).isInstanceOf(NumberFormatException.class);
    }

    @Test
    void parsesMilestoneWarningsAndRejectsMalformedLists() {
        var rules = SettingsFixtures.rules(Map.of());
        assertThat(rules.warningSeconds()).containsExactlyInAnyOrder(300, 60, 30, 10, 5, 4, 3, 2, 1);
        assertThat(rules.edit(WARNINGS, "").warningSeconds()).isEmpty();
        assertThat(rules.edit(WARNINGS, " 600 ,60,60").warningSeconds()).containsExactlyInAnyOrder(600, 60);
        assertThatIllegalArgumentException().isThrownBy(() -> rules.edit(WARNINGS, "60,soon"));
        assertThatIllegalArgumentException().isThrownBy(() -> rules.edit(WARNINGS, "0"));
        assertThatIllegalArgumentException().isThrownBy(() -> rules.edit(WARNINGS, "60,,30"));
    }

    @Test
    void appliesSeedBlacklistToManualEdits() {
        var rules = SettingsFixtures.rules(Map.of("uhc.seed-blacklist", "0,-2,42"));
        assertThatIllegalArgumentException().isThrownBy(() -> rules.edit(SEED, "42"));
        assertThatIllegalArgumentException().isThrownBy(() -> rules.edit(SEED_BLACKLIST, "unknown"));
        assertThat(rules.edit(SEED, Long.toString(Long.MIN_VALUE)).worldSeed()).isEqualTo(Long.MIN_VALUE);
    }
}
