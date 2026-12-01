package us.jcedeno.nexus.game.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashSet;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class KitRollerTest {
    @Test
    void everyRollSpendsTheBudgetAndAvoidsDeadEnds() {
        var roller = new KitRoller<>(List.of(
            List.of(choice("iron", 2, 5), choice("diamond", 4, 1), choice("over budget", 20, 100)),
            List.of(choice("sharpness I", 2, 5), choice("sharpness II", 4, 1))), 6);
        var random = new Random(5489L);
        var rolls = new HashSet<List<String>>();

        for (int i = 0; i < 500; i++) {
            var roll = roller.roll(random);
            assertThat(roll).hasSize(2);
            assertThat(roll.stream().mapToInt(KitRoller.Choice::points).sum()).isEqualTo(6);
            rolls.add(roll.stream().map(KitRoller.Choice::value).toList());
        }
        assertThat(rolls).containsExactlyInAnyOrder(List.of("iron", "sharpness II"), List.of("diamond", "sharpness I"));
    }

    @Test
    void viableOptionsKeepTheirConfiguredWeights() {
        var roller = new KitRoller<>(List.of(
            List.of(choice("common", 5, 9), choice("rare", 5, 1), choice("impossible", 1, 100))), 5);
        var random = new Random(473L);
        int common = 0;

        for (int i = 0; i < 1000; i++) {
            if (roller.roll(random).getFirst().value().equals("common")) common++;
        }
        assertThat(common).isBetween(850, 950);
    }

    @Test
    void rejectsUnreachableConfiguration() {
        assertThatThrownBy(() -> new KitRoller<>(List.of(List.of(choice("iron", 2, 1))), 3))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unreachable");
    }

    private static KitRoller.Choice<String> choice(String item, int points, int weight) {
        return new KitRoller.Choice<>(item, points, weight);
    }
}
