package us.jcedeno.nexus.skywars;

import java.util.ArrayList;
import java.util.List;
import java.util.random.RandomGenerator;

/** Selects weighted entries without replacement, then rolls each stack's amount and enchantments. */
final class LootRoller {
    private LootRoller() {}

    record Range(int min, int max) {
        Range {
            if (min < 1 || max < min) {
                throw new IllegalArgumentException("Invalid positive range " + min + ".." + max);
            }
        }

        int roll(RandomGenerator random) {
            return (int) random.nextLong(min, (long) max + 1);
        }
    }

    record Weighted<T>(T value, int weight) {
        Weighted {
            if (weight < 1) {
                throw new IllegalArgumentException("Loot weight must be positive");
            }
        }
    }

    record Table<T>(List<T> guaranteed, List<Weighted<T>> pool, Range rolls) {
        Table {
            guaranteed = List.copyOf(guaranteed);
            pool = List.copyOf(pool);
        }

        List<T> select(RandomGenerator random) {
            var available = new ArrayList<>(pool);
            var selected = new ArrayList<>(guaranteed);
            long weight = available.stream().mapToLong(Weighted::weight).sum();
            int draws = Math.min(rolls.roll(random), available.size());
            for (int draw = 0; draw < draws; draw++) {
                long pick = random.nextLong(weight);
                int index = 0;
                while (pick >= available.get(index).weight()) {
                    pick -= available.get(index++).weight();
                }
                var entry = available.remove(index);
                selected.add(entry.value());
                weight -= entry.weight();
            }
            return List.copyOf(selected);
        }
    }
}
