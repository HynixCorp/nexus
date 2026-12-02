package us.jcedeno.nexus.bridge;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import us.jcedeno.nexus.game.GameSettings;

record BridgeSettings(String mode, int teamSize, int capacity, int minimum, boolean ranked,
                      int goals, int cageSeconds, int matchSeconds, int overtimeSeconds,
                      int arrowSeconds, Arena arena, Kit kit, Mutator mutator) {
    static final List<String> MODES = List.of("solo", "doubles", "fours", "solo-ranked", "doubles-ranked", "fours-ranked");
    enum Mutator { NONE, WIND, TRIDENT, MACE }

    record Arena(int y, int distance, int length, int width, int depth, int midLength, int midWidth,
                 int laneWidth, int spawnOffset, int goalOffset, int goalRadius, int goalDepth, int cageHeight, int cageLength,
                 int cageWidth, int buildWidth, int buildHeight, int voidDepth, int budget) {}

    record Kit(int blocks, int apples, int windCharges, int riptideLevel, Material sword,
               Material bow, Material pickaxe, List<Material> armour, String trimPattern,
               String redTrim, String blueTrim) {}

    static BridgeSettings load(ConfigurationSection yaml, Map<String, String> overrides, int serverCapacity,
                               boolean custom, LocalDate date) {
        var settings = new GameSettings(overrides, yaml);
        String mode = settings.string("game.mode", "solo");
        int size = settings.integer("teams.size", modeSize(mode), 1, 4);
        if (size != 1 && size != 2 && size != 4) throw new IllegalArgumentException("Bridge teams.size must be 1, 2 or 4");
        int ceiling = Math.min(2 * size, serverCapacity > 0 ? serverCapacity : 2 * size);
        if (ceiling < size + 1) throw new IllegalArgumentException("Bridge needs capacity for two teams");
        int capacity = settings.integer("game.max-players", ceiling, size + 1, ceiling);
        if (settings.integer("game.max-players", capacity, 1, capacity) < size + 1) {
            throw new IllegalArgumentException("Bridge game.max-players must fit two sides");
        }
        var arena = new Arena(
            arena(settings, "floor-y", 72, -32, 250), arena(settings, "island-distance", 20, 12, 48),
            arena(settings, "island-half-length", 6, 6, 12), arena(settings, "island-half-width", 6, 4, 12),
            arena(settings, "island-depth", 3, 1, 8), arena(settings, "mid-half-length", 3, 1, 8),
            arena(settings, "mid-half-width", 4, 2, 8), arena(settings, "lane-half-width", 1, 0, 4),
            arena(settings, "spawn-offset", 2, 0, 8), arena(settings, "goal-offset", 4, 1, 8),
            arena(settings, "goal-radius", 1, 0, 2), arena(settings, "goal-depth", 4, 3, 10),
            arena(settings, "cage-height", 3, 3, 6), arena(settings, "cage-half-length", 1, 1, 3),
            arena(settings, "cage-half-width", 2, 2, 6), arena(settings, "build-half-width", 4, 2, 12),
            arena(settings, "build-height", 6, 2, 16), arena(settings, "void-depth", 15, 6, 64),
            arena(settings, "blocks-per-tick", 768, 64, 2048));
        if (arena.distance - arena.length <= arena.midLength || arena.width <= arena.cageWidth
                || arena.width < arena.laneWidth + 2 || arena.midWidth < arena.laneWidth
                || arena.length <= arena.spawnOffset + arena.cageLength
                || arena.length <= arena.goalOffset + arena.goalRadius
                || arena.spawnOffset + arena.goalOffset <= arena.cageLength + arena.goalRadius
                || arena.voidDepth <= arena.goalDepth
                || arena.buildWidth < arena.laneWidth || arena.buildWidth < arena.midWidth)
            throw new IllegalArgumentException("Bridge arena settings overlap or leave no room for an objective");
        var armours = values(settings, yaml, "bridge.kit.armour", "leather_boots,leather_leggings,leather_chestplate,leather_helmet");
        if (armours.size() != 4) throw new IllegalArgumentException("Bridge kit armour needs four materials");
        var kit = new Kit(
            settings.integer("bridge.kit.blocks", 128, 1, 128),
            settings.integer("bridge.kit.apples", 6, 1, 64),
            settings.integer("bridge.kit.wind-charges", 4, 1, 64),
            settings.integer("bridge.kit.riptide-level", 2, 1, 3),
            material(settings.string("bridge.kit.sword", "iron_sword")),
            material(settings.string("bridge.kit.bow", "bow")),
            material(settings.string("bridge.kit.pickaxe", "diamond_pickaxe")),
            armours.stream().map(BridgeSettings::material).toList(),
            settings.string("bridge.kit.trim-pattern", "bolt"),
            settings.string("bridge.kit.trim-red", "redstone"), settings.string("bridge.kit.trim-blue", "lapis"));
        boolean ranked = mode.equals("ranked") || mode.endsWith("-ranked");
        if (custom && ranked) throw new IllegalArgumentException("Custom Bridge cannot use a ranked queue mode");
        int minimum = ranked ? 2 * size : settings.integer("game.min-players", custom ? 2 : capacity, 2, capacity);
        if (ranked && capacity < minimum) throw new IllegalArgumentException("Ranked Bridge needs a full roster");
        return new BridgeSettings(mode, size, capacity, minimum, ranked,
            settings.integer("bridge.goals-to-win", 5, 1, 10),
            settings.integer("bridge.cage-seconds", 3, 0, 30),
            settings.integer("bridge.match-seconds", 480, 1, 3600),
            settings.integer("bridge.overtime-seconds", 90, 1, 600),
            settings.integer("bridge.arrow-cooldown-seconds", 4, 1, 60),
            arena, kit, mutator(settings, yaml, date));
    }

    private static int arena(GameSettings settings, String key, int fallback, int minimum, int maximum) {
        return settings.integer("bridge.arena." + key, fallback, minimum, maximum);
    }

    private static int modeSize(String mode) {
        return switch (mode.replace("-ranked", "")) {
            case "doubles", "duos", "2v2", "teams-2" -> 2;
            case "fours", "squads", "4v4", "teams-4" -> 4;
            default -> 1;
        };
    }

    private static Material material(String name) {
        var material = Material.matchMaterial(name);
        if (material == null || !material.isItem() || material.isAir()) {
            throw new IllegalArgumentException("Invalid Bridge kit item " + name);
        }
        return material;
    }

    private static List<String> values(GameSettings settings, ConfigurationSection yaml, String key, String fallback) {
        return !settings.overrides().containsKey(key) && yaml.isList(key) ? yaml.getStringList(key)
            : Arrays.stream(settings.string(key, fallback).split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    static Mutator mutator(GameSettings settings, ConfigurationSection yaml, LocalDate date) {
        String selection = settings.string("bridge.mutator", "rotation");
        if (selection.equalsIgnoreCase("rotation")) {
            var entries = values(settings, yaml, "bridge.rotation.entries", "none,wind,trident,mace");
            if (entries.isEmpty()) return Mutator.NONE;
            int days = settings.integer("bridge.rotation.days-per-entry", 1, 1, 365);
            selection = entries.get(Math.floorMod(Math.floorDiv(date.toEpochDay(), days), entries.size()));
        }
        return Mutator.valueOf(selection.toUpperCase(Locale.ROOT));
    }
}
