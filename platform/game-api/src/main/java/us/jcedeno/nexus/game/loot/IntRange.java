package us.jcedeno.nexus.game.loot;

import java.util.random.RandomGenerator;
import org.bukkit.configuration.ConfigurationSection;

/** Inclusive integer range. YAML accepts an integer or a min/max mapping. */
public record IntRange(int min, int max) {
    public IntRange {
        if (min > max) throw new IllegalArgumentException("inverted range " + min + ".." + max);
    }
    public int sample(RandomGenerator random) { return (int) random.nextLong(min, (long) max + 1); }

    public static IntRange read(ConfigurationSection node, String key, int fallback, int lower, int upper) {
        var section = node.getConfigurationSection(key);
        int a = section == null ? node.getInt(key, fallback) : section.getInt("min", fallback);
        int b = section == null ? a : section.getInt("max", a);
        if (a < lower || b > upper) throw new IllegalArgumentException(node.getCurrentPath() + "." + key + " out of bounds");
        return new IntRange(a, b);
    }
}
