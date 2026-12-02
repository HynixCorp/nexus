package us.jcedeno.nexus.murdermystery;

import org.bukkit.configuration.ConfigurationSection;
import us.jcedeno.nexus.core.status.ServerContext;
import us.jcedeno.nexus.game.GameSettings;

/** Murder Mystery settings from the game config and server template overrides. */
record MatchSettings(Mode mode, int minimum, int capacity, int countdown, int limit, int afk,
                     int afkWarning, int ambience, int reminders, Mansion mansion, Weapons weapons,
                     Gold gold, Infection infection) {
    record Mansion(int height, int rooms, int width, int depth, int corridor, int blocksPerTick) {}
    record Weapons(int arrowCooldown, int throwCooldown, int throwRange, int throwSpeed,
                   int sprintCooldown, int sprintDuration, int decoyCooldown) {}
    record Gold(int cost, int interval, int initial) {}
    record Infection(int lastSurvivor, int spawnProtection) {}

    static MatchSettings load(ConfigurationSection yaml, ServerContext context) {
        var settings = new GameSettings(context.settings(), yaml);
        Mode mode = Mode.parse(settings.string("game.mode", "classic"));
        int platformCap = context.maxPlayers() > 0 ? context.maxPlayers() : 16;
        if (platformCap < mode.minimum) {
            throw new IllegalArgumentException("Murder Mystery capacity must allow " + mode.minimum + " players");
        }
        int capacity = settings.integer("game.max-players", 16, 1, Math.min(32, platformCap));
        if (capacity < mode.minimum) {
            throw new IllegalArgumentException("game.max-players must allow " + mode.minimum + " players in " + mode.id);
        }
        return new MatchSettings(mode, settings.integer("murdermystery.min-players." + mode.id,
            mode.minimum, mode.minimum, capacity), capacity, seconds(settings, "countdown-seconds", 10, 1, 120),
            seconds(settings, "time-limit-seconds", 300, 5, 3600),
            seconds(settings, "afk-seconds", 75, 10, 3600),
            seconds(settings, "afk-warning-seconds", 12, 1, 60),
            seconds(settings, "ambience-seconds", 24, 1, 600),
            seconds(settings, "reminder-seconds", 60, 1, 600),
            new Mansion(value(settings, "arena.height", 80, 0, 250), value(settings, "arena.rooms-per-wing", 3, 2, 5),
                value(settings, "arena.room-width", 12, 10, 16), value(settings, "arena.room-depth", 10, 8, 16),
                value(settings, "arena.hall-width", 5, 3, 9), value(settings, "arena.blocks-per-tick", 1200, 128, 5000)),
            new Weapons(seconds(settings, "weapons.bow-cooldown-seconds", 3, 1, 60),
                seconds(settings, "weapons.throw-cooldown-seconds", 7, 1, 60),
                value(settings, "weapons.throw-range", 24, 2, 48),
                value(settings, "weapons.throw-speed-blocks-per-second", 24, 4, 80),
                seconds(settings, "weapons.sprint-cooldown-seconds", 25, 1, 120),
                seconds(settings, "weapons.sprint-duration-seconds", 3, 1, 20),
                seconds(settings, "weapons.decoy-cooldown-seconds", 25, 1, 120)),
            new Gold(value(settings, "gold.cost", 10, 1, 64),
                seconds(settings, "gold.spawn-seconds", 3, 1, 60), value(settings, "gold.initial-piles", 6, 0, 40)),
            new Infection(seconds(settings, "infection.last-survivor-seconds", 15, 0, 120),
                seconds(settings, "infection.spawn-protection-seconds", 2, 0, 10)));
    }

    private static int value(GameSettings settings, String key, int fallback, int min, int max) {
        return settings.integer("murdermystery." + key, fallback, min, max);
    }

    private static int seconds(GameSettings settings, String key, int fallback, int min, int max) {
        return 20 * value(settings, key, fallback, min, max);
    }
}
