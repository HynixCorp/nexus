package us.jcedeno.nexus.guard;

import java.util.EnumMap;
import org.bukkit.configuration.ConfigurationSection;

final class GuardPolicy {
    record Rule(double limit, int buffer, double confidence, boolean enabled, long budgetNanos) {}

    final EnumMap<Check, Rule> rules = new EnumMap<>(Check.class);
    final double decay, alert, action, minimumConfidence;
    final int cooldown, maxPing, maxTick, recovery, probe, grace, suspend;
    final int regularSpreadMs;
    final boolean kick, flag;

    GuardPolicy(ConfigurationSection config) {
        int budget = positive(config, "budget.micros-per-tick-per-check");
        regularSpreadMs = positive(config, "checks.autoclick.maximum-spread-ms");
        for (Check c : Check.values()) {
            String root = "checks." + c.key + ".";
            rules.put(c, new Rule(number(config, root + "limit"), positive(config, root + "buffer"),
                probability(config, root + "confidence"), config.getBoolean(root + "enabled", true),
                1000L * (config.contains(root + "budget-micros") ? positive(config, root + "budget-micros") : budget)));
        }
        decay = number(config, "decay-per-second");
        alert = number(config, "alerts.level");
        action = Math.max(alert, number(config, "actions.level"));
        minimumConfidence = probability(config, "actions.minimum-confidence");
        cooldown = positive(config, "alerts.cooldown-seconds");
        maxPing = positive(config, "latency.maximum-ms");
        maxTick = positive(config, "latency.maximum-tick-ms");
        recovery = positive(config, "latency.recovery-ticks");
        probe = positive(config, "latency.probe-period-ticks");
        grace = positive(config, "mechanic-grace-ticks");
        suspend = positive(config, "budget.suspend-ticks");
        kick = config.getBoolean("actions.kick");
        flag = config.getBoolean("actions.flag-ranked");
    }

    private static double number(ConfigurationSection cfg, String key) {
        double value = cfg.getDouble(key, Double.NaN);
        if (!Double.isFinite(value) || value <= 0) throw new IllegalArgumentException(key);
        return value;
    }

    private static int positive(ConfigurationSection cfg, String key) {
        int value = cfg.getInt(key);
        if (value < 1) throw new IllegalArgumentException(key);
        return value;
    }

    private static double probability(ConfigurationSection cfg, String key) {
        double value = number(cfg, key);
        if (value > 1) throw new IllegalArgumentException(key);
        return value;
    }
}
