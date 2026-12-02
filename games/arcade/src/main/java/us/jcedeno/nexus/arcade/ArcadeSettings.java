package us.jcedeno.nexus.arcade;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;

/** Validates the Arcade defaults and per-server overrides. */
record ArcadeSettings(ConfigurationSection yaml, Map<String, String> overrides) {
    enum Mode {
        BLOCKPARTY, PROPHUNT, HOLEINTHEWALL, ZOMBIES, PAINTBALL, QUAKE, DRAGONESCAPE;

        String id() {
            return name().toLowerCase(Locale.ROOT);
        }

        static Mode parse(String value) {
            return valueOf(value.strip().toUpperCase(Locale.ROOT));
        }

        static List<Mode> rotation(String value) {
            var modes = Arrays.stream(value.split(",", -1)).map(Mode::parse).toList();
            if (modes.size() > 12) {
                throw new IllegalArgumentException("Arcade rotations are limited to 12 games");
            }
            return modes;
        }

        static List<String> ids() {
            return Arrays.stream(values()).map(Mode::id).toList();
        }
    }

    String value(String key) {
        String value = overrides.getOrDefault(key, yaml.getString(key));
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing Arcade setting " + key);
        }
        return value.strip();
    }

    int integer(String key, int min, int max) {
        return (int) bounded(key, Integer.parseInt(value(key)), min, max);
    }

    double decimal(String key, double min, double max) {
        return bounded(key, Double.parseDouble(value(key)), min, max);
    }

    long ticks(String key, int min, int max) {
        return integer(key, min, max) * 20L;
    }

    private static double bounded(String key, double value, double min, double max) {
        if (!Double.isFinite(value) || value < min || value > max) {
            throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
        }
        return value;
    }

    List<String> list(String key) {
        List<String> values = overrides.containsKey(key)
            ? Arrays.stream(value(key).split(",", -1)).map(String::strip).toList()
            : yaml.getList(key, List.of()).stream().map(Object::toString).toList();
        if (values.isEmpty() || values.stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("Missing entries for " + key);
        }
        return values;
    }

    Material material(String key, boolean block) {
        return parseMaterial(key, value(key), block);
    }

    List<Material> palette(String key, boolean block) {
        return list(key).stream().map(entry -> parseMaterial(key, entry, block)).distinct().toList();
    }

    private static Material parseMaterial(String key, String input, boolean block) {
        Material material = Material.matchMaterial(input);
        if (material == null || (block && (!material.isBlock() || !material.isSolid() || material.hasGravity()))
            || (!block && !material.isItem())) {
            throw new IllegalArgumentException("Invalid material in " + key + ": " + input);
        }
        return material;
    }

    String mode() {
        String name = value("game.mode").toLowerCase(Locale.ROOT);
        return name.equals("mixed") ? name : Mode.parse(name).id();
    }

    List<Mode> rotation() {
        return mode().equals("mixed") ? Mode.rotation(value("arcade.rotation")) : List.of(Mode.parse(mode()));
    }

    long seed() {
        String value = value("arcade.seed");
        return value.equalsIgnoreCase("random") ? ThreadLocalRandom.current().nextLong() : Long.parseLong(value);
    }

    List<Integer> points() {
        var points = list("arcade.placement-points").stream().map(Integer::parseInt).toList();
        if (points.size() > 24 || points.getFirst() <= 0 || points.getFirst() > 100) {
            throw new IllegalArgumentException("Arcade placement points need 1–24 entries and a positive first award");
        }
        int previous = points.getFirst();
        for (int value : points) {
            bounded("arcade.placement-points", value, 0, previous);
            previous = value;
        }
        return points;
    }

    int radius(Mode mode) {
        return integer("arcade." + mode.id() + ".radius", 8, 24);
    }
}
