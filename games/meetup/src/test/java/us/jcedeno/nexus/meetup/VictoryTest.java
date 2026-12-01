package us.jcedeno.nexus.meetup;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class VictoryTest {
    private final Map<String, String> sides = Map.of("Alex", "red", "Steve", "blue", "Sunny", "red");
    private final List<String> roster = List.of("Alex", "Steve", "Sunny");

    @Test
    void awardsLastSurvivingSoloPlayer() {
        assertThat(Victory.decide(roster, List.of("Steve"), Function.identity())).contains(List.of("Steve"));
    }

    @Test
    void waitsForOneSideAndAwardsItsEntireOriginalRoster() {
        assertThat(Victory.decide(roster, List.of("Alex", "Steve"), sides::get)).isEmpty();
        assertThat(Victory.decide(roster, List.of("Alex"), sides::get)).contains(List.of("Alex", "Sunny"));
    }

    @Test
    void simultaneousEliminationOfAllRemainingPlayersIsADraw() {
        assertThat(Victory.decide(roster, List.of(), sides::get)).contains(List.of());
    }

    @Test
    void teamModesKeepAtLeastTwoSidesWithSmallOrOddLobbies() {
        assertThat(Victory.group(List.of("Alex", "Steve"), 4))
            .containsExactly(List.of("Alex"), List.of("Steve"));
        assertThat(Victory.group(roster, 2)).containsExactly(List.of("Alex", "Sunny"), List.of("Steve"));
        assertThat(Victory.group(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9), 4))
            .containsExactly(List.of(1, 4, 7), List.of(2, 5, 8), List.of(3, 6, 9));
    }
}
