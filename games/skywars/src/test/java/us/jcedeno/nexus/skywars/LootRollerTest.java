package us.jcedeno.nexus.skywars;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Random;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.skywars.LootRoller.Range;
import us.jcedeno.nexus.skywars.LootRoller.Table;
import us.jcedeno.nexus.skywars.LootRoller.Weighted;

class LootRollerTest {
    @Test
    void selectsGuaranteedAndEachPoolEntryAtMostOnce() {
        var table = new Table<>(List.of("blocks"),
            List.of(new Weighted<>("sword", 5), new Weighted<>("bow", 2)), new Range(8, 8));
        assertThat(table.select(new Random(42))).containsExactlyInAnyOrder("blocks", "sword", "bow");
        assertThat(table.select(new Random(42))).isEqualTo(table.select(new Random(42)));
    }

    @Test
    void weightsSelectTheCorrectEntryOnEitherSideOfTheBoundary() {
        var table = new Table<>(List.of(),
            List.of(new Weighted<>("sword", 5), new Weighted<>("bow", 2)), new Range(1, 1));
        assertThat(table.select(fixedDraw(4))).containsExactly("sword");
        assertThat(table.select(fixedDraw(5))).containsExactly("bow");
    }

    @Test
    void rollsBothRangeEndpointsAndRejectsInvalidValues() {
        var random = new SplittableRandom(9);
        var range = new Range(2, 3);
        var rolls = random.ints(50).map(ignored -> range.roll(random)).boxed().toList();
        assertThat(rolls).containsOnly(2, 3);
        assertThatThrownBy(() -> new Range(2, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Weighted<>("bow", 0)).isInstanceOf(IllegalArgumentException.class);
    }

    private static Random fixedDraw(long draw) {
        return new Random(1) {
            @Override
            public long nextLong(long bound) {
                return draw;
            }
        };
    }
}
