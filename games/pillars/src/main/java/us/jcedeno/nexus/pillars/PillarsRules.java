package us.jcedeno.nexus.pillars;

import java.util.Locale;
import java.util.random.RandomGenerator;
import org.bukkit.configuration.ConfigurationSection;
import us.jcedeno.nexus.game.GameSettings;

record PillarsRules(int seats, int minimum, int spacing, int height, int top, int interval, int afkTicks,
                    int limitTicks, int partyWait, double gravity, int startingBlocks, int charges,
                    Modifier modifier, ItemPool pool) {
    enum Modifier {
        CLASSIC, LOW_GRAVITY, DOUBLE_ITEMS, ONLY_BLOCKS, MACE_MADNESS;

        static Modifier parse(String name) {
            return valueOf(name.toUpperCase(Locale.ROOT).replace('-', '_'));
        }

        String key() { return name().toLowerCase(Locale.ROOT).replace('_', '-'); }
    }

    static PillarsRules load(GameSettings settings, ConfigurationSection config, RandomGenerator random) {
        int seats = settings.integer("pillars.capacity", 12, 2, 32);
        String selected = settings.string("pillars.modifier", "rotation");
        if (selected.equals("rotation")) {
            var rotation = config.getStringList("pillars.rotation");
            if (rotation.isEmpty()) throw new IllegalArgumentException("Empty Pillars modifier rotation");
            rotation.forEach(Modifier::parse);
            selected = rotation.get(random.nextInt(rotation.size()));
        }
        double gravity = config.getDouble("pillars.low-gravity");
        if (!(gravity > 0 && gravity < 0.08)) throw new IllegalArgumentException("Invalid low gravity");
        return new PillarsRules(seats, settings.integer("pillars.minimum", 2, 2, seats),
            settings.integer("pillars.spacing", 10, 5, 32), settings.integer("pillars.height", 24, 5, 64),
            settings.integer("pillars.top-y", 80, 32, 192), settings.integer("pillars.interval-ticks", 60, 1, 1200),
            settings.integer("pillars.afk-seconds", 90, 2, 3600) * 20,
            settings.integer("pillars.limit-seconds", 480, 5, 3600) * 20,
            settings.integer("pillars.party-wait-seconds", 15, 1, 60) * 20, gravity,
            settings.integer("pillars.starting-blocks", 8, 1, 64), settings.integer("pillars.mace-wind-charges", 4, 1, 64),
            Modifier.parse(selected), new ItemPool(config.getConfigurationSection("pillars.items")));
    }
}
