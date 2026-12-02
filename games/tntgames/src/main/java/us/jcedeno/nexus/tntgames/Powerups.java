package us.jcedeno.nexus.tntgames;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Per-match usage limits and absolute cooldowns for independent abilities. */
final class Powerups {
    enum Power {
        DOUBLE_JUMP("double-jump"), WIND_CHARGE("wind-charge"), TRIPLE_SHOT("triple-shot"), REPULSOR("repulsor");

        final String id;

        Power(String id) {
            this.id = id;
        }
    }

    record Rule(int cooldown, int uses, double strength, double lift, double radius) {}
    private record Key(UUID player, Power power) {}
    private record Use(int count, long readyAt) {}

    private final Map<Power, Rule> rules;
    private final Map<Key, Use> uses = new HashMap<>();

    Powerups(Map<Power, Rule> rules) {
        this.rules = rules;
    }

    Rule rule(Power power) {
        return rules.get(power);
    }

    int remaining(UUID player, Power power) {
        int limit = rule(power).uses();
        return limit < 0 ? -1 : limit - uses.getOrDefault(new Key(player, power), new Use(0, 0)).count();
    }

    boolean ready(UUID player, Power power, long tick) {
        return remaining(player, power) != 0 && uses.getOrDefault(new Key(player, power), new Use(0, 0)).readyAt() <= tick;
    }

    boolean activate(UUID player, Power power, long tick) {
        if (!ready(player, power, tick)) return false;
        var key = new Key(player, power);
        var previous = uses.getOrDefault(key, new Use(0, 0));
        uses.put(key, new Use(previous.count() + 1, tick + rule(power).cooldown()));
        return true;
    }
}
