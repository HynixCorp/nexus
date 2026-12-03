package us.jcedeno.nexus.races;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.bukkit.configuration.Configuration;
import us.jcedeno.nexus.core.status.ServerContext;

record RaceSettings(Mode mode, int minimum, int capacity, long seed, long limit, long finishWindow, long afk,
                    long afkWarning, long minimumBestMillis, int buildBudget, int shafts, Deathrun deathrun, Parkour parkour, Boat boat) {
    enum Mode {
        DROPPER, DEATHRUN, PARKOUR, BOAT;

        String id() { return name().toLowerCase(Locale.ROOT); }

        static List<String> ids() {
            return Arrays.stream(values()).map(Mode::id).toList();
        }
    }

    record Deathrun(int sections, int rounds, int trappers, long intermission, int active, int cooldown,
                    double arrowSpeed, double gustSpeed) {}
    record Parkour(int sections, double horizontal, double vertical) {}
    record Boat(int laps, int cooldown, int boostWeight, int gustWeight, int slowWeight, double boostSpeed,
                double gustSpeed, double gustRadius, int slowTicks, double slowMultiplier) {}

    String course() {
        int length = switch (mode) {
            case DROPPER -> shafts;
            case DEATHRUN -> deathrun.sections();
            case PARKOUR -> parkour.sections();
            case BOAT -> boat.laps();
        };
        return "v1-" + Long.toUnsignedString(seed, 36) + "-" + length;
    }

    static RaceSettings load(Configuration config, ServerContext context) {
        var values = new Values(config, context);
        var mode = Mode.valueOf(values.get("game.mode", "dropper").toUpperCase(Locale.ROOT));
        int contextLimit = context.maxPlayers() > 0 ? context.maxPlayers() : 16;
        int capacity = values.integer("game.max-players", 16, 2, Math.min(16, Math.max(2, contextLimit)));
        long afk = values.seconds("afk-seconds", 45, 1, 600);
        int active = values.race("deathrun.trap-active-ticks", 50, 1, 200);
        return new RaceSettings(mode, values.integer("game.min-players", 2, 2, capacity), capacity,
            values.number("races.seed", 173), values.seconds("limit-seconds", 180, 10, 900),
            values.seconds("finish-window-seconds", 25, 1, 120), afk,
            Math.min(afk, values.seconds("afk-warning-seconds", 10, 0, 60)),
            values.race(mode.id() + ".minimum-best-ms", switch (mode) {
                case DROPPER -> 2000;
                case DEATHRUN -> 6000;
                case PARKOUR -> 4000;
                case BOAT -> 8000;
            }, 1, 900_000),
            values.race("build-blocks-per-tick", 1024, 64, 4096),
            values.race("dropper.shafts", 3, 1, 8),
            new Deathrun(values.race("deathrun.sections", 8, 1, 16), values.race("deathrun.rounds", 3, 1, 9),
                values.race("deathrun.trappers", 2, 1, 2), values.seconds("deathrun.intermission-seconds", 5, 1, 30),
                active, values.race("deathrun.trap-cooldown-ticks", 140, active, 600),
                values.decimal("deathrun.arrow-speed", 1.5, 0.3, 2.5), values.decimal("deathrun.gust-speed", 1, 0.3, 2)),
            new Parkour(values.race("parkour.sections", 6, 1, 12),
                values.decimal("parkour.wind-horizontal", 0.66, 0.5, 0.9),
                values.decimal("parkour.wind-vertical", 1, 0.8, 1.25)),
            new Boat(values.race("boat.laps", 3, 1, 9), values.race("boat.item-cooldown-ticks", 120, 1, 600),
                values.race("boat.item-weights.boost", 1, 1, 100), values.race("boat.item-weights.gust", 1, 1, 100),
                values.race("boat.item-weights.slow", 1, 1, 100), values.decimal("boat.boost-speed", 0.6, 0.1, 1),
                values.decimal("boat.gust-speed", 0.42, 0.15, 0.8), values.decimal("boat.gust-radius", 5, 1, 8),
                values.race("boat.slow-trap-ticks", 140, 10, 600), values.decimal("boat.slow-multiplier", 0.35, 0.1, 0.9)));
    }

    private record Values(Configuration config, ServerContext context) {
        String get(String key, String fallback) {
            return context.setting(key).orElseGet(() -> config.getString(key, fallback));
        }

        long number(String key, long fallback) {
            try {
                return Long.parseLong(get(key, Long.toString(fallback)));
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }

        double decimal(String key, double fallback, double min, double max) {
            try {
                double value = Double.parseDouble(get("races." + key, Double.toString(fallback)));
                return Double.isFinite(value) ? Math.clamp(value, min, max) : fallback;
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }

        int integer(String key, int fallback, int min, int max) {
            return Math.clamp(number(key, fallback), min, max);
        }

        int race(String key, int fallback, int min, int max) {
            return integer("races." + key, fallback, min, max);
        }

        long seconds(String key, int fallback, int min, int max) {
            return race(key, fallback, min, max) * 20L;
        }
    }
}
