package us.jcedeno.nexus.arcade;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class PartyScoresTest {
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private final UUID third = UUID.randomUUID();

    @Test void rotationsPreserveOrderAndAllowRematches() {
        assertThat(ArcadeSettings.Mode.rotation("blockparty, PROPHUNT, blockparty"))
            .containsExactly(ArcadeSettings.Mode.BLOCKPARTY, ArcadeSettings.Mode.PROPHUNT, ArcadeSettings.Mode.BLOCKPARTY);
        assertThatIllegalArgumentException().isThrownBy(() -> ArcadeSettings.Mode.rotation("blockparty,"));
        assertThatIllegalArgumentException().isThrownBy(() -> ArcadeSettings.Mode.rotation("mixed"));
        assertThatIllegalArgumentException().isThrownBy(() -> ArcadeSettings.Mode.rotation("quake,".repeat(12) + "quake"));
    }

    @Test void tiedWinnersShareFirstAndSkipSecond() {
        var scores = new PartyScores(List.of(first, second, third), List.of(5, 3, 1));
        assertThat(scores.add(Set.of(first, second), Map.of(first, 7, second, 2, third, 10), Map.of(third, 1)))
            .containsExactlyInAnyOrderEntriesOf(Map.of(first, 5, second, 5, third, 2));
        assertThat(scores.add(Set.of(third), Map.of(first, 0, third, 4), Map.of()))
            .containsExactlyInAnyOrderEntriesOf(Map.of(first, 3, third, 5));
        assertThat(scores.podium(Set.of(first, second, third))).containsExactly(
            new PartyScores.Placement(first, 1, 8), new PartyScores.Placement(third, 2, 7),
            new PartyScores.Placement(second, 3, 5));
        assertThat(scores.podium(Set.of(second, third)).getFirst()).isEqualTo(new PartyScores.Placement(third, 1, 7));
    }

    @Test void drawsOnlyAwardBonusesAndUnscoredPlayersStayOffThePodium() {
        var scores = new PartyScores(List.of(first, second), List.of(5, 3, 1));
        assertThat(scores.add(Set.of(), Map.of(first, 0, second, 0), Map.of(second, 2)))
            .containsExactlyInAnyOrderEntriesOf(Map.of(first, 0, second, 2));
        assertThat(scores.podium(Set.of(first, second))).containsExactly(new PartyScores.Placement(second, 1, 2));
    }
}
