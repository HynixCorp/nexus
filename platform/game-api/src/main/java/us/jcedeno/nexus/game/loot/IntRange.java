package us.jcedeno.nexus.game.loot;

import java.util.random.RandomGenerator;
import org.bukkit.configuration.ConfigurationSection;

/** Inclusive integer range. YAML accepts an integer or a min/max mapping. */
public record IntRange(int min, int max) {
    public IntRange {
        if (min > max) throw new IllegalArgumentException("inverted range " + min + ".." + max);
    }
    public int sample(RandomGenerator random) { return (int) random.nextLong(min, (long) max + 1); }

    /** Parses a scalar or an inclusive range written as min..max. */
    public static IntRange parse(String value) {
        String[] parts = value.split("\\.\\.", -1);
        return switch (parts.length) {
            case 1 -> new IntRange(Integer.parseInt(parts[0]), Integer.parseInt(parts[0]));
            case 2 -> new IntRange(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
            default -> throw new IllegalArgumentException("Invalid range " + value);
        };
    }

    public static IntRange read(ConfigurationSection node, String key, int fallback, int lower, int upper) {
        var section = node.getConfigurationSection(key);
        int a = section == null ? integer(node, key, fallback) : integer(section, "min", fallback);
        int b = section == null ? a : integer(section, "max", a);
        if (a < lower || b > upper) throw new IllegalArgumentException(node.getCurrentPath() + "." + key + " out of bounds");
        return new IntRange(a, b);
    }

    private static int integer(ConfigurationSection node, String key, int fallback) {
        if (!node.contains(key)) return fallback;
        if (!node.isInt(key)) throw new IllegalArgumentException("Expected integer at " + node.getCurrentPath() + "." + key);
        return node.getInt(key);
    }
}
