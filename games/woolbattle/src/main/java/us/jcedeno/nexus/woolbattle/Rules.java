package us.jcedeno.nexus.woolbattle;

import java.util.EnumMap;
import java.util.Map;
import us.jcedeno.nexus.game.GameSettings;

record Rules(int capacity, int minimum, int teamSize, int lives, int matchTicks, int protectionTicks,
             int woolYield, int regrowTicks, int arrowTicks, int windTicks, int stickStrength,
             int bowStrength, int stickTicks, Arena.Layout layout, Map<Perk, Integer> cooldowns, int rescueTicks,
             Movement movement) {
    record Movement(double hitLift, double jumpForward, double jumpLift, double grapplePull, double grappleLift,
                    int grappleRange, double launcherSpeed) {}

    static Rules load(GameSettings settings, int serverCapacity, boolean hosted) {
        int size = settings.integer("teams.size", 4, 1, 4);
        int capacity = settings.integer("game.max-players", 4 * size, 2, 4 * size);
        if (serverCapacity >= 2) capacity = Math.min(capacity, serverCapacity);
        int minimum = settings.integer("game.min-players", hosted ? 2 : Math.min(8, capacity), 2, capacity);
        int radius = settings.integer("woolbattle.arena.radius", 7, 5, 12);
        var layout = new Arena.Layout(settings.integer("woolbattle.arena.floor-y", 80, 16, 240),
            settings.integer("woolbattle.arena.distance", 24, radius * 2 + 4, 64), radius,
            settings.integer("woolbattle.arena.build-height", 16, 6, 32),
            settings.integer("woolbattle.arena.void-depth", 20, 12, 48));
        var cooldowns = new EnumMap<Perk, Integer>(Perk.class);
        for (Perk perk : Perk.values()) {
            cooldowns.put(perk, 20 * settings.integer("woolbattle.perks." + perk.id + ".cooldown-seconds",
                perk.defaultCooldown, 1, 120));
        }
        return new Rules(capacity, minimum, size, settings.integer("woolbattle.lives", 5, 1, 10),
            20 * settings.integer("woolbattle.match-seconds", 900, 30, 3600),
            20 * settings.integer("woolbattle.spawn-protection-seconds", 2, 0, 10),
            settings.integer("woolbattle.shearing.yield", 4, 1, 16),
            20 * settings.integer("woolbattle.shearing.regrow-seconds", 3, 1, 30),
            20 * settings.integer("woolbattle.kit.arrow-seconds", 4, 1, 60),
            20 * settings.integer("woolbattle.kit.wind-seconds", 12, 2, 120),
            settings.integer("woolbattle.kit.stick-strength-percent", 135, 30, 220),
            settings.integer("woolbattle.kit.bow-strength-percent", 100, 30, 220),
            settings.integer("woolbattle.kit.stick-cooldown-ticks", 12, 4, 60), layout,
            Map.copyOf(cooldowns), 20 * settings.integer("woolbattle.perks.rescue.duration-seconds", 5, 1, 15),
            new Movement(percent(settings, "kit.hit-lift", 42), percent(settings, "perks.double-jump.horizontal", 80),
                percent(settings, "perks.double-jump.lift", 75), percent(settings, "perks.grapple.pull", 135),
                percent(settings, "perks.grapple.lift", 38), settings.integer("woolbattle.perks.grapple.range", 24, 4, 30),
                percent(settings, "perks.launcher.speed-multiplier", 150)));
    }

    private static double percent(GameSettings settings, String key, int fallback) {
        return settings.integer("woolbattle." + key + "-percent", fallback, 10, 250) / 100.0;
    }
}
