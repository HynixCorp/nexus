package us.jcedeno.nexus.game.loot;

import java.util.*;
import java.util.random.RandomGenerator;

/** Immutable weighted distribution sampled with integer arithmetic and a supplied RNG. */
public final class WeightedPool<T> {
    public record Entry<T>(T value, int weight) {
        public Entry {
            Objects.requireNonNull(value);
            if (weight < 1) throw new IllegalArgumentException("weight must be positive");
        }
    }
    private final List<T> values;
    private final long[] limits;

    public WeightedPool(Collection<Entry<T>> entries) {
        if (entries.isEmpty()) throw new IllegalArgumentException("empty pool");
        values = new ArrayList<>(entries.size());
        limits = new long[entries.size()];
        long total = 0;
        for (var entry : entries) {
            total = Math.addExact(total, entry.weight());
            limits[values.size()] = total;
            values.add(entry.value());
        }
    }

    public T draw(RandomGenerator random) {
        long roll = random.nextLong(limits[limits.length - 1]) + 1;
        int index = Arrays.binarySearch(limits, roll);
        return values.get(index < 0 ? -index - 1 : index);
    }
}
