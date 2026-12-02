package us.jcedeno.nexus.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.testing.MatchDriver;

class BridgeSettingsTest {
    private final LocalDate epoch = LocalDate.ofEpochDay(0);

    @Test void modesPickTheirTeamSizesAndRankedQueuesRequireFullRosters() {
        assertThat(load(Map.of(), epoch).teamSize()).isEqualTo(1);
        assertThat(load(Map.of("game.mode", "doubles-ranked", "game.min-players", "2"), epoch)).satisfies(rules -> {
            assertThat(rules.teamSize()).isEqualTo(2);
            assertThat(rules.ranked()).isTrue();
            assertThat(rules.minimum()).isEqualTo(4);
        });
        assertThat(load(Map.of("game.mode", "fours"), epoch).capacity()).isEqualTo(8);
        assertThat(load(Map.of("game.mode", "solo", "teams.size", "2"), epoch).capacity()).isEqualTo(4);
    }

    @Test void rotationUsesUtcDateIntervalsAndAcceptsAnExplicitMutator() {
        var rotation = Map.of("bridge.rotation.entries", "none,trident", "bridge.rotation.days-per-entry", "2");
        assertThat(load(rotation, epoch.plusDays(1)).mutator()).isEqualTo(BridgeSettings.Mutator.NONE);
        assertThat(load(rotation, epoch.plusDays(2)).mutator()).isEqualTo(BridgeSettings.Mutator.TRIDENT);
        assertThat(load(rotation, epoch.plusDays(4)).mutator()).isEqualTo(BridgeSettings.Mutator.NONE);
        assertThat(load(Map.of("bridge.mutator", "wind"), epoch).mutator()).isEqualTo(BridgeSettings.Mutator.WIND);
    }

    @Test void overlappingObjectivesAndUnsupportedTeamsFailBeforeArenaCreation() {
        assertThatIllegalArgumentException().isThrownBy(
            () -> load(Map.of("bridge.arena.spawn-offset", "0", "bridge.arena.goal-offset", "1"), epoch));
        assertThatIllegalArgumentException().isThrownBy(() -> load(Map.of("teams.size", "3"), epoch));
    }

    private BridgeSettings load(Map<String, String> overrides, LocalDate date) {
        return BridgeSettings.load(MatchDriver.yaml(getClass(), "config.yml"), overrides, 8, false, date);
    }
}
