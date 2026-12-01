package us.jcedeno.nexus.hungergames;

import java.util.List;
import java.util.random.RandomGenerator;

/** Weighted sampling with replacement. Stack sizes and enchantment levels are inclusive. */
record LootRoll<T>(int min, int max, List<Entry<T>> entries, int totalWeight) {
    record Entry<T>(T item, int weight, int min, int max, int lowLevel, int highLevel) {
        Entry {
            if (weight <= 0 || min < 1 || min > max || lowLevel < 0 || lowLevel > highLevel)
                throw new IllegalArgumentException("Invalid loot entry " + item);
        }
    }
    record Drop<T>(T item, int amount, int level) {}

    LootRoll(int min, int max, List<Entry<T>> entries) {
        this(min, max, List.copyOf(entries), entries.stream().mapToInt(Entry::weight).reduce(0, Math::addExact));
        if (min < 1 || max > 27 || min > max || entries.isEmpty()) throw new IllegalArgumentException("Invalid loot table");
    }

    List<Drop<T>> roll(RandomGenerator random) {
        int count = random.nextInt(min, max + 1);
        return java.util.stream.IntStream.range(0, count).mapToObj(i -> draw(random)).toList();
    }

    private Drop<T> draw(RandomGenerator random) {
        int ticket = random.nextInt(totalWeight);
        for (var entry : entries) {
            if (ticket < entry.weight()) {
                return new Drop<>(entry.item(), random.nextInt(entry.min(), entry.max() + 1),
                    random.nextInt(entry.lowLevel(), entry.highLevel() + 1));
            }
            ticket -= entry.weight();
        }
        throw new IllegalStateException("Unreachable ticket");
    }
}
