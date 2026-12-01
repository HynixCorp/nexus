package us.jcedeno.nexus.meetup;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.bukkit.configuration.ConfigurationSection;
import us.jcedeno.nexus.game.world.BorderSchedule.Shrink;

/** Frozen startup settings, with instance overrides taking precedence over local defaults. */
record MeetupSettings(int minimum, int capacity, int countdown, int freeze, int scatterTimeout,
        Shrink border, int finale, int minY, int maxY, int campDamage, boolean reroll,
        boolean voting, int ballotSize, List<Scenario> pool, int noClean, int timeBomb,
        int soupCount, int soupHeal, int headRegen) {

    static MeetupSettings read(ConfigurationSection yaml, Map<String, String> overrides) {
        var in = new Input(yaml, overrides);
        int capacity = in.number("max-players", 64, 2, 64);
        int minY = in.number("anti-camp-min-y", 54, -60, 64);
        int maxY = in.number("anti-camp-max-y", 80, 65, 319);
        var border = new Shrink(in.number("border-radius", 125, 100, 150),
            in.number("final-radius", 8, 2, 30), in.number("border-hold-seconds", 45, 0, 3600),
            in.number("border-shrink-seconds", 300, 1, 3600));
        List<Scenario> pool = Arrays.stream(in.get("scenarios",
                "no_clean,bowless,rodless,fireless,soup,absorptionless,time_bomb,double_health").split(","))
            .map(s -> Scenario.valueOf(s.strip().toUpperCase(Locale.ROOT).replace('-', '_'))).distinct().toList();
        int ballotSize = in.number("ballot-size", 4, 3, 5);
        if (pool.size() < ballotSize) throw new IllegalArgumentException("Scenario pool is smaller than the ballot");
        return new MeetupSettings(in.number("min-players", 2, 2, capacity), capacity,
            in.number("countdown-seconds", 15, 1, 300), in.number("freeze-seconds", 5, 1, 30),
            in.number("scatter-timeout-seconds", 30, 1, 120), border,
            in.number("finale-seconds", 180, 1, 3600), minY, maxY,
            in.number("anti-camp-damage", 4, 1, 40), in.flag("reroll", true), in.flag("voting", true),
            ballotSize, pool, in.number("no-clean-seconds", 8, 1, 60),
            in.number("time-bomb-seconds", 20, 1, 90), in.number("soup-count", 4, 1, 12),
            in.number("soup-heal", 6, 1, 20), in.number("golden-head-regen-seconds", 10, 5, 60));
    }

    private record Input(ConfigurationSection yaml, Map<String, String> overrides) {
        String get(String key, String fallback) {
            String path = "meetup." + key;
            return overrides.getOrDefault(path, yaml.getString(path, fallback));
        }

        int number(String key, int fallback, int minimum, int maximum) {
            return Math.clamp(Integer.parseInt(get(key, Integer.toString(fallback))), minimum, maximum);
        }

        boolean flag(String key, boolean fallback) {
            return switch (get(key, Boolean.toString(fallback)).toLowerCase(Locale.ROOT)) {
                case "true" -> true;
                case "false" -> false;
                default -> throw new IllegalArgumentException("Expected boolean for meetup." + key);
            };
        }
    }
}
