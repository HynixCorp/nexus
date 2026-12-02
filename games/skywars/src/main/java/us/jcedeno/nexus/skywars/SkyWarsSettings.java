package us.jcedeno.nexus.skywars;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.configuration.ConfigurationSection;

/** Validated settings from the server template and the plugin's YAML defaults. */
record SkyWarsSettings(Mode mode, LootMode lootMode, long seed, int minimum, int capacity,
                       int countdownSeconds, Arena arena, SuddenDeath suddenDeath, EventTimeline timeline,
                       double knockback, double knockbackLift,
                       boolean vaults, int cageRise, int rockets) {
    enum Mode {
        SOLO("solo", 1), DOUBLES("doubles", 2), TEAMS_4("teams-4", 4);

        final String id;
        final int teamSize;

        Mode(String id, int teamSize) {
            this.id = id;
            this.teamSize = teamSize;
        }

        static Mode parse(String value) {
            return switch (value.toLowerCase(Locale.ROOT)) {
                case "solo", "insane", "vault", "elytra-start" -> SOLO;
                case "doubles", "duos" -> DOUBLES;
                case "teams-4" -> TEAMS_4;
                default -> throw new IllegalArgumentException("Unsupported game.mode: " + value);
            };
        }
    }

    enum LootMode { NORMAL, INSANE }
    enum Hazard { RISING_VOID, BORDER_SHRINK }

    record Arena(int spawnCount, int height, int spawnRadius, int sideRadius, int centerRadius,
                 int sideCount, int gap, int blocksPerTick) {}

    record SuddenDeath(Hazard hazard, double baseVoidY, double risePerSecond, int shrinkSeconds, int finalBorder) {}

    static SkyWarsSettings load(ConfigurationSection yaml, Map<String, String> overrides, int platformCapacity) {
        var config = new Config(yaml, overrides);
        String queue = config.value("game.mode").toLowerCase(Locale.ROOT);
        Mode mode = Mode.parse(queue);
        LootMode lootMode = queue.equals("insane") ? LootMode.INSANE
            : LootMode.valueOf(config.value("skywars.loot-mode").toUpperCase(Locale.ROOT));
        boolean elytra = queue.equals("elytra-start");
        String seedValue = config.value("skywars.seed");
        long seed = seedValue.equalsIgnoreCase("random") ? ThreadLocalRandom.current().nextLong()
            : Long.parseLong(seedValue);
        int spawns = config.integer("skywars.spawn-islands." + mode.id, 2, 24);
        int capacity = Math.min(spawns * mode.teamSize, platformCapacity > 0 ? platformCapacity : Integer.MAX_VALUE);
        if (overrides.containsKey("game.max-players") || yaml.contains("game.max-players")) {
            capacity = Math.min(capacity, config.integer("game.max-players", 2, 96));
        }
        int minimum = config.integer("skywars.min-players." + mode.id, 2, capacity);
        var arena = new Arena(spawns,
            config.integer("skywars.arena.height", -16, 250),
            config.integer("skywars.arena.spawn-radius", 6, 18),
            config.integer("skywars.arena.side-radius", 3, 12),
            config.integer("skywars.arena.center-radius", 8, 24),
            config.integer("skywars.arena.side-islands", 0, 12),
            config.integer("skywars.arena.island-gap", 3, 24),
            config.integer("skywars.arena.blocks-per-tick", 64, 8192));
        var hazard = Hazard.valueOf(config.value("skywars.sudden-death.type")
            .toUpperCase(Locale.ROOT).replace('-', '_'));
        var suddenDeath = new SuddenDeath(hazard,
            config.decimal("skywars.sudden-death.void-base-y", -60, arena.height() - 8),
            config.decimal("skywars.sudden-death.void-rise-per-second", 0.1, 20),
            config.integer("skywars.sudden-death.border-shrink-seconds", 1, 600),
            config.integer("skywars.sudden-death.final-border-size", 4, 128));
        var timeline = new EventTimeline(
            config.integer("skywars.events.first-refill-seconds", 1, 3600),
            config.integer("skywars.events.second-refill-seconds", 2, 3600),
            config.integer("skywars.events.sudden-death-seconds", 3, 3600),
            config.integer("skywars.events.match-limit-seconds", 4, 3600));
        config.integer("game.kill-credit-seconds", 0, 3600);
        return new SkyWarsSettings(mode, lootMode, seed, minimum, capacity,
            config.integer("skywars.countdown-seconds", 1, 120), arena, suddenDeath, timeline,
            config.decimal("skywars.projectiles.knockback", 0, 2),
            config.decimal("skywars.projectiles.lift", 0, 1), config.flag("skywars.vault", queue.equals("vault")),
            elytra ? config.integer("skywars.elytra-start.cage-rise", 8, Math.min(64, 305 - arena.height())) : 0,
            elytra ? config.integer("skywars.elytra-start.rockets", 1, 64) : 0);
    }

    private record Config(ConfigurationSection yaml, Map<String, String> overrides) {
        String value(String key) {
            String value = overrides.getOrDefault(key, yaml.getString(key));
            if (value == null) {
                throw new IllegalArgumentException("Missing SkyWars setting " + key);
            }
            return value.strip();
        }

        boolean flag(String key, boolean fallback) {
            String value = overrides.getOrDefault(key, yaml.getString(key, Boolean.toString(fallback)));
            return switch (value.strip().toLowerCase(Locale.ROOT)) {
                case "true" -> true;
                case "false" -> false;
                default -> throw new IllegalArgumentException(key + " must be true or false");
            };
        }

        int integer(String key, int min, int max) {
            int value = Integer.parseInt(value(key));
            checkBounds(key, value, min, max);
            return value;
        }

        double decimal(String key, double min, double max) {
            double value = Double.parseDouble(value(key));
            checkBounds(key, value, min, max);
            return value;
        }

        private static void checkBounds(String key, double value, double min, double max) {
            if (!Double.isFinite(value) || value < min || value > max) {
                throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
            }
        }
    }
}
