package us.jcedeno.nexus.skyblock;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import java.time.Duration;
import java.time.Month;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Biome;
import org.bukkit.configuration.ConfigurationSection;

record RealmConfig(String world, PlotGrid grid, int viewDistance, int simulationDistance, Duration reset, Duration invite, int warps,
                   int entities, int hoppers, int crafters, double minTps, int scans,
                   int points, Map<Material, Integer> values, Map<Material, Integer> supplies,
                   Map<String, Starter> starters, Map<Upgrade, List<Tier>> upgrades,
                   int basaltTier, Map<String, Goal> challenges, Map<String, Goal> rewards,
                   Map<Material, Integer> sell, Map<Material, Integer> buy,
                   int maxPrice, int maxListings, int logEntries, Trial trial) {
    enum Upgrade { SIZE, MEMBERS, GENERATOR }

    record Starter(List<Integer> months, Biome biome, int radius, Material top, Material fill, Material base) {}
    record Tier(int value, int level, int price) {}
    record Goal(int level, long placed, Material block, int count, int coins, Map<Material, Integer> items) {
        boolean met(Island island, RealmConfig config) {
            return island.level(config) >= level && island.placed >= placed
                && (block == null || island.count(block) >= count);
        }
    }

    record Trial(long period, long open, int level, int breezes, int coins, Map<Material, Integer> items) {
        long window(long now) {
            return Math.floorDiv(now, period);
        }

        boolean active(long now) {
            return Math.floorMod(now, period) < open;
        }
    }

    static RealmConfig load(ConfigurationSection c) {
        var grid = new PlotGrid(c.getInt("grid-spacing"), c.getInt("grid-columns"), c.getInt("surface-y"));
        var starters = new LinkedHashMap<String, Starter>();
        var occupiedMonths = new java.util.HashSet<Integer>();
        var startersSection = section(c, "starters");
        for (String name : startersSection.getKeys(false)) {
            var entry = section(startersSection, name);
            var biome = RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME).get(NamespacedKey.minecraft(entry.getString("biome", "")));
            var months = List.copyOf(entry.getIntegerList("months"));
            if (biome == null || months.isEmpty()
                || months.stream().anyMatch(month -> month < 1 || month > 12 || !occupiedMonths.add(month))) {
                throw new IllegalArgumentException("Invalid biome or overlapping months in starter " + name);
            }
            starters.put(name, new Starter(months, biome, bounded(entry, "radius", 4, 6),
                block(entry, "top"), block(entry, "fill"), block(entry, "base")));
        }
        if (occupiedMonths.size() != 12) throw new IllegalArgumentException("Starter months must cover the year");

        var upgrades = new java.util.EnumMap<Upgrade, List<Tier>>(Upgrade.class);
        for (Upgrade upgrade : Upgrade.values()) {
            var entries = c.getMapList("upgrades." + upgrade.name().toLowerCase(java.util.Locale.ROOT));
            var tiers = new ArrayList<Tier>();
            for (var entry : entries) {
                int value = number(entry, "value", 0);
                int max = switch (upgrade) {
                    case SIZE -> grid.spacing() / 2 - 24;
                    case MEMBERS -> 64;
                    case GENERATOR -> 1200;
                };
                int min = upgrade == Upgrade.SIZE ? 8 : 1;
                int level = number(entry, "level", 0);
                int price = number(entry, "price", 0);
                if (value < min || value > max || (!tiers.isEmpty() && (price < 1 || level < 1))
                    || (tiers.isEmpty() && (price != 0 || level != 0))) {
                    throw new IllegalArgumentException("Invalid tier for " + upgrade);
                }
                if (!tiers.isEmpty()) {
                    int previous = tiers.getLast().value();
                    if (upgrade == Upgrade.GENERATOR ? value >= previous : value <= previous) {
                        throw new IllegalArgumentException("Upgrade tiers must improve " + upgrade);
                    }
                }
                tiers.add(new Tier(value, level, price));
            }
            if (tiers.isEmpty()) throw new IllegalArgumentException("Missing tiers for " + upgrade);
            upgrades.put(upgrade, List.copyOf(tiers));
        }
        int period = bounded(c, "trials.period-minutes", 1, 1440);
        var trial = new Trial(Duration.ofMinutes(period).toMillis(),
            Duration.ofMinutes(bounded(c, "trials.open-minutes", 1, period)).toMillis(),
            bounded(c, "trials.level", 0, 100_000), bounded(c, "trials.breezes", 1, 8),
            bounded(c, "trials.coins", 0, 1_000_000), materials(c, "trials.items", false, 64));
        String world = c.getString("world", "");
        if (!world.matches("[a-zA-Z0-9_-]{1,32}")) throw new IllegalArgumentException("Invalid SkyBlock world name");
        double minTps = c.getDouble("min-tps", 17);
        if (!(minTps > 0 && minTps <= 20)) throw new IllegalArgumentException("Invalid SkyBlock lag threshold");
        int viewDistance = bounded(c, "view-distance", 3, 12);
        return new RealmConfig(world, grid, viewDistance, bounded(c, "simulation-distance", 3, viewDistance),
            Duration.ofHours(bounded(c, "reset-cooldown-hours", 1, 8760)),
            Duration.ofMinutes(bounded(c, "invite-minutes", 1, 1440)),
            bounded(c, "warps-per-island", 1, 32), bounded(c, "entity-limit", 8, 500),
            bounded(c, "hopper-limit", 1, 128), bounded(c, "crafter-limit", 1, 128),
            minTps, bounded(c, "scan-chunks-per-cycle", 1, 8),
            bounded(c, "points-per-level", 1, 100_000), materials(c, "block-values", true, 100_000),
            materials(c, "starter-items", false, 64), Map.copyOf(starters), Map.copyOf(upgrades),
            bounded(c, "basalt-tier", 1, upgrades.get(Upgrade.GENERATOR).size()),
            goals(c, "challenges"), goals(c, "level-rewards"), materials(c, "shop-sell", false, 1_000_000),
            materials(c, "shop-buy", false, 1_000_000), bounded(c, "market.max-price", 1, 1_000_000_000),
            bounded(c, "market.listings-per-player", 1, 32), bounded(c, "market.log-entries", 1, 100_000), trial);
    }

    Tier tier(Upgrade upgrade, int index) {
        var tiers = upgrades.get(upgrade);
        return tiers.get(Math.min(index, tiers.size() - 1));
    }

    String season(Month month) {
        return starters.entrySet().stream().filter(entry -> entry.getValue().months().contains(month.getValue()))
            .findFirst().orElseThrow().getKey();
    }

    private static int number(Map<?, ?> entry, String key, int fallback) {
        Object value = entry.get(key);
        if (value == null) return fallback;
        if (value instanceof Integer integer) return integer;
        throw new IllegalArgumentException("Expected integer for " + key);
    }

    private static Map<String, Goal> goals(ConfigurationSection root, String path) {
        var result = new LinkedHashMap<String, Goal>();
        var goals = section(root, path);
        for (String name : goals.getKeys(false)) {
            var c = section(goals, name);
            Material block = c.contains("block") ? block(c, "block") : null;
            result.put(name, new Goal(bounded(c, "level", 0, 100_000),
                c.contains("placed") ? bounded(c, "placed", 1, 1_000_000) : 0, block,
                block == null ? 0 : bounded(c, "count", 1, 100_000),
                c.contains("coins") ? bounded(c, "coins", 0, 1_000_000) : 0,
                materials(c, "items", false, 64)));
        }
        return Map.copyOf(result);
    }

    private static Map<Material, Integer> materials(ConfigurationSection root, String path, boolean blocks, int max) {
        var c = section(root, path);
        var map = new java.util.EnumMap<Material, Integer>(Material.class);
        for (String key : c.getKeys(false)) {
            Material material = Material.matchMaterial(key);
            if (material == null || (blocks ? !material.isBlock() || material.isAir() : !material.isItem())) {
                throw new IllegalArgumentException("Invalid material " + key + " in " + c.getCurrentPath());
            }
            map.put(material, bounded(c, key, 1, max));
        }
        return Map.copyOf(map);
    }

    private static Material block(ConfigurationSection c, String path) {
        Material material = Material.matchMaterial(c.getString(path, ""));
        if (material == null || !material.isBlock() || !material.isSolid()) {
            throw new IllegalArgumentException("Expected a solid block for " + c.getCurrentPath() + "." + path);
        }
        return material;
    }

    private static ConfigurationSection section(ConfigurationSection c, String path) {
        var section = c.getConfigurationSection(path);
        if (section == null) throw new IllegalArgumentException("Missing SkyBlock config section " + path);
        return section;
    }

    private static int bounded(ConfigurationSection c, String path, int min, int max) {
        int value = c.getInt(path);
        if (!c.isInt(path) || value < min || value > max) {
            throw new IllegalArgumentException("Invalid SkyBlock config value " + c.getCurrentPath() + "." + path);
        }
        return value;
    }
}
