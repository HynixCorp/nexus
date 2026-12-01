package us.jcedeno.nexus.game;

import java.util.*;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.game.loot.*;
import static org.assertj.core.api.Assertions.*;

class LootTest {
    @Test void everyIntegerInEachWeightedIntervalMapsToItsEntry() {
        var pool = new WeightedPool<>(List.of(new WeightedPool.Entry<>("common", 3), new WeightedPool.Entry<>("rare", 1)));
        for (int i = 0; i < 4; i++) {
            long result = i;
            var rng = new RandomGenerator() {
                public long nextLong() { return result; }
                public long nextLong(long bound) { assertThat(bound).isEqualTo(4); return result; }
            };
            assertThat(pool.draw(rng)).isEqualTo(i == 3 ? "rare" : "common");
        }
    }

    @Test void invalidWeightsAndRangesFailAtLoadTime() {
        assertThatThrownBy(() -> new WeightedPool.Entry<>("item", 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IntRange(2, 1)).isInstanceOf(IllegalArgumentException.class);
        var rng = new Random(42);
        var range = new IntRange(1, 3);
        assertThat(java.util.stream.IntStream.range(0, 100).map(i -> range.sample(rng)).distinct().sorted().toArray())
            .containsExactly(1, 2, 3);
    }
}
