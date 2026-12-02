package us.jcedeno.nexus.defusal;

import java.util.LinkedHashMap;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import us.jcedeno.nexus.game.GameSettings;

record DefusalRules(int capacity, int minimum, boolean competitive, int winsNeeded, int halftime,
                    Timing timing, Economy economy, Utility utility, Map<String, Weapon> weapons) {
    record Timing(long buy, long live, long plant, long fuse, long defuse, long kitDefuse, long intermission) {}
    record Economy(int starting, int maximum, int win, int loss, int lossStep, int lossCap, int kill, int plant, int defuse) {}
    record Utility(int armor, int kit, int concussion, int smoke, int flash, int grenadeLifetime,
                   double concussionRadius, int concussionTicks, double smokeRadius, int smokeTicks,
                   double flashRadius, int flashTicks) {}
    record Weapon(Material model, int price, double damage, double headMultiplier, double range, double spread,
                  double recoil, int cooldown, int magazine, int reload) {}

    static DefusalRules load(ConfigurationSection yaml, Map<String, String> overrides, int limit, boolean hosted) {
        var settings = new GameSettings(overrides, yaml);
        int seats = settings.integer("teams.size", 5, 1, 5) * 2;
        int capacity = settings.integer("game.max-players", seats, 2, limit > 0 ? Math.min(seats, Math.max(2, limit)) : seats);
        int minimum = settings.integer("game.min-players", hosted ? 2 : capacity, 2, capacity);
        if (!settings.string("game.mode", "classic").equals("classic")) {
            throw new IllegalArgumentException("Defusal only supports the classic queue mode");
        }
        var timing = new Timing(seconds(settings, "buy", 15), seconds(settings, "round", 100),
            seconds(settings, "plant", 3), seconds(settings, "fuse", 35), seconds(settings, "defuse", 8),
            seconds(settings, "kit-defuse", 4), seconds(settings, "intermission", 5));
        if (timing.kitDefuse() > timing.defuse()) throw new IllegalArgumentException("Defusal kit must not slow defusing");
        var economy = new Economy(money(settings, "starting", 800), money(settings, "maximum", 12000),
            money(settings, "win", 3000), money(settings, "loss", 1400), money(settings, "loss-step", 400),
            money(settings, "loss-bonus-cap", 3000), money(settings, "kill", 300), money(settings, "plant", 300),
            money(settings, "defuse", 300));
        if (economy.starting() > economy.maximum() || economy.loss() > economy.lossCap()) {
            throw new IllegalArgumentException("Defusal economy limits are below their starting values");
        }
        var utility = new Utility(utility(settings, "armor-price", 500, 20000), utility(settings, "kit-price", 400, 20000),
            utility(settings, "concussion-price", 200, 20000), utility(settings, "smoke-price", 300, 20000),
            utility(settings, "flash-price", 250, 20000), utility(settings, "grenade-lifetime-ticks", 35, 100),
            number(settings, "utility.concussion-radius", 4, 0.5, 12), utility(settings, "concussion-ticks", 40, 200),
            number(settings, "utility.smoke-radius", 2.6, 0.5, 6), utility(settings, "smoke-ticks", 160, 600),
            number(settings, "utility.flash-radius", 8, 0.5, 16), utility(settings, "flash-ticks", 60, 200));
        var weapons = new LinkedHashMap<String, Weapon>();
        for (String id : new String[] {"rivet", "reed", "sounder"}) {
            String path = "weapons." + id + ".";
            Material model = Material.matchMaterial(settings.string("defusal." + path + "model", ""));
            if (model != Material.CROSSBOW && model != Material.BOW && model != Material.TRIDENT) {
                throw new IllegalArgumentException("Invalid Defusal weapon model for " + id);
            }
            weapons.put(id, new Weapon(model, settings.integer("defusal." + path + "price", 0, 0, 20000),
                number(settings, path + "damage", 5, 1, 40), number(settings, path + "head-multiplier", 1.8, 1, 4),
                number(settings, path + "range", 30, 2, 64), number(settings, path + "spread", 0.01, 0, 0.3),
                number(settings, path + "recoil", 0.01, 0, 0.1),
                settings.integer("defusal." + path + "cooldown-ticks", 7, 1, 120),
                settings.integer("defusal." + path + "magazine", 10, 1, 64),
                settings.integer("defusal." + path + "reload-ticks", 30, 1, 120)));
        }
        return new DefusalRules(capacity, minimum, settings.bool("defusal.competitive", false),
            settings.integer("defusal.wins-needed", 7, 1, 30), settings.integer("defusal.halftime-rounds", 6, 1, 29),
            timing, economy, utility, Map.copyOf(weapons));
    }

    private static long seconds(GameSettings settings, String key, int fallback) {
        return 20L * settings.integer("defusal." + key + "-seconds", fallback, 1, 600);
    }

    private static int money(GameSettings settings, String key, int fallback) {
        return settings.integer("defusal.economy." + key, fallback, 0, 20000);
    }

    private static int utility(GameSettings settings, String key, int fallback, int max) {
        return settings.integer("defusal.utility." + key, fallback, 1, max);
    }

    private static double number(GameSettings settings, String key, double fallback, double min, double max) {
        try {
            double parsed = Double.parseDouble(settings.string("defusal." + key, Double.toString(fallback)));
            return Double.isFinite(parsed) ? Math.clamp(parsed, min, max) : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
