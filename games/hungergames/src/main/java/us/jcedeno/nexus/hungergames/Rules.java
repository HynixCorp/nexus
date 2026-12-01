package us.jcedeno.nexus.hungergames;

import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.configuration.ConfigurationSection;

record Rules(long seed, int radius, int seats, int minimum, int houses, int trees, int batch,
             int countdown, int freeze, boolean explosive, int grace, int refill,
             int feast, int warning, int threshold, int deadline, int shrink, int diameter,
             int finale, int recycle, int earnInterval, int earnPoints, int pointCap, int cooldown) {

    static Rules load(ConfigurationSection config, Map<String, String> overrides, int capacity) {
        var reader = new Reader(config, overrides);
        String value = reader.get("seed");
        long seed = value.equalsIgnoreCase("random") ? ThreadLocalRandom.current().nextLong() : Long.parseLong(value);
        int seats = Math.min(capacity, reader.number("pedestals", 2, 48));
        int min = reader.number("min-players", 2, 48);
        if (min > seats) throw new IllegalArgumentException("min-players exceeds available seats");
        boolean explosive = switch (reader.get("early-leave")) {
            case "teleport" -> false;
            case "explode" -> true;
            default -> throw new IllegalArgumentException("early-leave must be teleport or explode");
        };
        return new Rules(seed, reader.number("radius", 64, 256), seats, min,
            reader.number("houses", 3, 16), reader.number("trees", 0, 512),
            reader.number("chunks-per-batch", 1, 8), reader.seconds("lobby-countdown"),
            reader.seconds("pedestal-countdown"), explosive, reader.seconds("grace-seconds"),
            reader.seconds("refill-seconds"), reader.seconds("feast-seconds"), reader.seconds("feast-warning"),
            reader.number("deathmatch-players", 2, 48), reader.seconds("deathmatch-seconds"),
            reader.seconds("border-shrink-seconds"), reader.number("final-diameter", 2, 24),
            reader.seconds("final-seconds"), reader.seconds("recycle-seconds"), reader.seconds("sponsor.earn-interval"),
            reader.number("sponsor.points-per-interval", 1, 100), reader.number("sponsor.point-cap", 1, 1000),
            reader.seconds("sponsor.cooldown-seconds"));
    }

    private record Reader(ConfigurationSection config, Map<String, String> overrides) {
        String get(String key) {
            String path = "hungergames." + key;
            return overrides.getOrDefault(path, config.getString(path));
        }

        int number(String key, int min, int max) {
            int value = Integer.parseInt(get(key));
            if (value < min || value > max) throw new IllegalArgumentException(key + " outside " + min + ".." + max);
            return value;
        }

        int seconds(String key) { return number(key, 1, 86400); }
    }
}
