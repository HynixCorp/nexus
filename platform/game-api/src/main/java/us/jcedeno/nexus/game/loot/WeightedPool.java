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
    private final List<Entry<T>> entries;
    private final long[] limits;

    public WeightedPool(Collection<Entry<T>> entries) {
        if (entries.isEmpty()) throw new IllegalArgumentException("empty pool");
        this.entries = List.copyOf(entries);
        limits = new long[this.entries.size()];
        long total = 0;
        for (int index = 0; index < limits.length; index++) {
            total = Math.addExact(total, this.entries.get(index).weight());
            limits[index] = total;
        }
    }

    /** Samples one entry, leaving the distribution intact. */
    public T draw(RandomGenerator random) {
        long roll = random.nextLong(limits[limits.length - 1]) + 1;
        int index = Arrays.binarySearch(limits, roll);
        return entries.get(index < 0 ? -index - 1 : index).value();
    }

    /**
     * Samples distinct entries in weighted draw order. Repeated values in different entries may
     * appear more than once. Counts larger than the pool are capped at the number of entries.
     */
    public List<T> drawWithoutReplacement(int count, RandomGenerator random) {
        if (count < 0) throw new IllegalArgumentException("count must be non-negative");
        int draws = Math.min(count, entries.size());
        if (draws == 0) return List.of();
        var remaining = new ArrayList<>(entries);
        var selected = new ArrayList<T>(draws);
        long total = limits[limits.length - 1];
        for (int draw = 0; draw < draws; draw++) {
            long ticket = random.nextLong(total);
            int index = 0;
            while (ticket >= remaining.get(index).weight()) ticket -= remaining.get(index++).weight();
            var entry = remaining.remove(index);
            selected.add(entry.value());
            total -= entry.weight();
        }
        return List.copyOf(selected);
    }
}
