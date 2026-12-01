package us.jcedeno.nexus.hungergames;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class LootRollTest {
    @Test void honorsWeightedTicketBoundaries() {
        var table = new LootRoll<>(1, 1, List.of(new LootRoll.Entry<>("food", 3, 1, 1, 0, 0),
            new LootRoll.Entry<>("blade", 2, 1, 1, 1, 1)));
        for (int ticket = 0; ticket < 5; ticket++) {
            final int pick = ticket;
            var random = new Random(0) {
                @Override public int nextInt(int bound) {
                    assertThat(bound).isEqualTo(5);
                    return pick;
                }
            };
            assertThat(table.roll(random).getFirst().item()).isEqualTo(ticket < 3 ? "food" : "blade");
        }
    }

    @Test void rollsInclusiveAmountsLevelsAndCountsDeterministically() {
        var table = new LootRoll<>(2, 4, List.of(new LootRoll.Entry<>("arrows", 1, 2, 5, 0, 2)));
        var first = new Random(12);
        var replay = new Random(12);
        var counts = new TreeSet<Integer>();
        var amounts = new TreeSet<Integer>();
        var levels = new TreeSet<Integer>();
        for (int i = 0; i < 100; i++) {
            var drops = table.roll(first);
            assertThat(drops).isEqualTo(table.roll(replay));
            counts.add(drops.size());
            drops.forEach(drop -> { amounts.add(drop.amount()); levels.add(drop.level()); });
        }
        assertThat(counts).containsExactly(2, 3, 4);
        assertThat(amounts).containsExactly(2, 3, 4, 5);
        assertThat(levels).containsExactly(0, 1, 2);
    }

    @Test void rejectsUnusableTablesAndOverflowingOdds() {
        assertThatIllegalArgumentException().isThrownBy(() -> new LootRoll<>(1, 2, List.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> new LootRoll.Entry<>("x", 0, 1, 1, 0, 0));
        var heavy = new LootRoll.Entry<>("x", Integer.MAX_VALUE, 1, 1, 0, 0);
        assertThatExceptionOfType(ArithmeticException.class).isThrownBy(() -> new LootRoll<>(1, 1, List.of(heavy, heavy)));
    }
}
