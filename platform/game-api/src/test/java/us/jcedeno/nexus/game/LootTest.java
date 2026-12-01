package us.jcedeno.nexus.game;

import java.util.*;
import java.util.random.RandomGenerator;
import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.loot.*;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.*;

class LootTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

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

    @Test void drawsWithoutReplacementAndKeepsTheOriginalPoolReusable() {
        var pool = new WeightedPool<>(List.of(new WeightedPool.Entry<>("sword", 5), new WeightedPool.Entry<>("bow", 2)));
        assertThat(pool.drawWithoutReplacement(9, fixedDraw(5))).containsExactly("bow", "sword");
        assertThat(pool.drawWithoutReplacement(1, fixedDraw(4))).containsExactly("sword");
        assertThat(pool.drawWithoutReplacement(1, fixedDraw(5))).containsExactly("bow");
        assertThat(pool.drawWithoutReplacement(0, new Random(1))).isEmpty();
    }

    @Test void lootRollsInclusiveStackCountsAndOptionalEnchantmentLevels() {
        var item = new ItemRoll(Material.IRON_SWORD, new IntRange(1, 1),
            Map.of(Enchantment.SHARPNESS, new IntRange(0, 2)));
        var tier = new LootTable.Tier(new IntRange(2, 4),
            new WeightedPool<>(List.of(new WeightedPool.Entry<>(item, 1))));
        var random = new Random(12);
        var replay = new Random(12);
        var counts = new TreeSet<Integer>();
        var levels = new TreeSet<Integer>();
        for (int i = 0; i < 100; i++) {
            var drops = tier.roll(random);
            counts.add(drops.size());
            assertThat(drops).isEqualTo(tier.roll(replay));
            drops.forEach(drop -> levels.add(drop.getEnchantmentLevel(Enchantment.SHARPNESS)));
        }
        assertThat(counts).containsExactly(2, 3, 4);
        assertThat(levels).containsExactly(0, 1, 2);
    }

    private static RandomGenerator fixedDraw(long draw) {
        return new RandomGenerator() {
            @Override public long nextLong() { return draw; }
            @Override public long nextLong(long bound) { return Math.min(draw, bound - 1); }
        };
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
