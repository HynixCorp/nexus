package us.jcedeno.nexus.bedwars;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.game.GameSettings;

/** Bed Wars server settings and the selected rules for a single match. */
record BedWarsSettings(
    Mode mode, int minimum, int capacity, int countdown, Layout layout, int respawn, int protection,
    int bedsAt, int dragonsAt, int dragonAttack, int limit, int shoutCooldown, int trapQueue, int trapRadius,
    Supply iron, Supply gold, Supply forgeEmerald, Supply diamond, Supply emerald, Utility utility, Mutator mutator, EggRules eggs
) {
    enum Mode {
        SOLO("solo", 8, 1), DOUBLES("doubles", 8, 2), FOURS("fours", 4, 4),
        EGG_SOLO("eggwars-solo", 8, 1), EGG_DOUBLES("eggwars-doubles", 8, 2), EGG_FOURS("eggwars-fours", 4, 4);

        boolean eggWars() { return this == EGG_SOLO || this == EGG_DOUBLES || this == EGG_FOURS; }

        final String id;
        final int teams;
        final int size;

        Mode(String id, int teams, int size) {
            this.id = id;
            this.teams = teams;
            this.size = size;
        }

        static Mode read(String mode, String size) {
            Mode configured = switch (mode.toLowerCase(Locale.ROOT)) {
                case "doubles", "duos", "teams-2" -> DOUBLES;
                case "fours", "squads", "teams-4" -> FOURS;
                case "solo" -> SOLO;
                case "eggwars-solo" -> EGG_SOLO;
                case "eggwars-doubles" -> EGG_DOUBLES;
                case "eggwars-fours" -> EGG_FOURS;
                case "" -> null;
                default -> throw new IllegalArgumentException("Invalid Bed Wars game.mode: " + mode);
            };
            Mode sized = switch (size) {
                case "1" -> SOLO;
                case "2" -> DOUBLES;
                case "4" -> FOURS;
                case "" -> null;
                default -> throw new IllegalArgumentException("Bed Wars teams.size must be 1, 2, or 4");
            };
            if (configured != null && sized != null && configured.size != sized.size)
                throw new IllegalArgumentException("Bed Wars game.mode and teams.size disagree");
            return configured != null ? configured : sized == null ? SOLO : sized;
        }
    }

    record Layout(int height, int upper, int lower, int voidOffset, int teamRadius, int diamondRadius,
                  int baseSize, int diamondSize, int midSize, int depth, int spawnOffset, int bedOffset,
                  int generatorOffset, int shopOffset, int shopSide, int crafterOffset, int emeraldSpread,
                  int spectatorHeight, int spawnRadius, int shopRadius,
                  int generatorRadius, int borderPadding, int blocksPerTick) {
        boolean buildHeight(int y) { return y >= height - lower && y <= height + upper; }
    }

    record Supply(List<Integer> intervals, List<Integer> tierAt, int cap) {
        Supply {
            if (intervals.isEmpty() || intervals.stream().anyMatch(value -> value < 0)
                || tierAt.size() >= intervals.size()) {
                throw new IllegalArgumentException("Invalid Bed Wars generator intervals");
            }
            for (int index = 0, previous = 0; index < tierAt.size(); index++) {
                int value = tierAt.get(index);
                if (value <= previous) throw new IllegalArgumentException("Generator tier times must increase");
                previous = value;
            }
            intervals = List.copyOf(intervals);
            tierAt = List.copyOf(tierAt);
        }

        int interval(int tier) { return intervals.get(Math.min(tier, intervals.size() - 1)); }
    }

    record Utility(double fireballSpeed, float fireballYield, int tntFuse, float tntYield, int milk,
                   int eggTicks, int towerHeight, int towerRadius) {}

    record EggRules(int hits, int cooldownTicks, int autoForgePrice, List<Integer> publicPrices) {
        static EggRules load(GameSettings source) {
            var prices = source.defaults().getIntegerList("bedwars.eggwars.public-prices");
            if (prices.isEmpty() || prices.stream().anyMatch(price -> price <= 0))
                throw new IllegalArgumentException("Egg Wars public generator prices must be positive");
            return new EggRules(integer(source, "eggwars.hits", 3, 2, 32),
                integer(source, "eggwars.hit-cooldown-ticks", 10, 1, 200),
                integer(source, "eggwars.auto-forge-diamonds", 3, 1, 64), List.copyOf(prices));
        }
    }

    record Vaults(int distance, int count, NamespacedKey loot, List<Reward> rewards) {}
    record Reward(Material material, int amount) {
        ItemStack stack() { return ItemStack.of(material, amount); }
    }
    record Forge(int seconds, Material material, int ingredients, Material result) {}
    record Mutator(String id, String shopGroup, double fallMultiplier, int shopUnlock, Vaults vaults, Forge forge) {}

    static BedWarsSettings load(GameSettings source, int limit, LocalDate today) {
        Mode mode = Mode.read(source.string("game.mode", ""), source.string("teams.size", ""));
        int capacity = Math.min(mode.teams * mode.size, limit > 0 ? limit : Integer.MAX_VALUE);
        if (capacity <= mode.size) throw new IllegalArgumentException("Bed Wars needs room for at least two teams");
        int minimum = source.integer("game.min-players",
            source.integer("bedwars.minimum." + mode.id, mode.size * 2, mode.size + 1, capacity), mode.size + 1, capacity);
        int countdown = source.integer("game.countdown-seconds", 12, 1, 120);
        Layout layout = new Layout(
            arena(source, "height", 80, 10, 240), arena(source, "build-above-floor", 24, 3, 64),
            arena(source, "build-below-floor", 24, 1, 64), arena(source, "void-below-floor", 34, 8, 64),
            arena(source, "team-radius", 54, 12, 180), arena(source, "diamond-radius", 33, 6, 150),
            arena(source, "base-size", 8, 5, 16), arena(source, "diamond-size", 3, 1, 8),
            arena(source, "mid-size", 12, 4, 24), arena(source, "island-depth", 4, 1, 10),
            arena(source, "spawn-offset", -3, -12, 12), arena(source, "bed-offset", 4, -12, 12),
            arena(source, "generator-offset", -6, -12, 12), arena(source, "shop-offset", 1, -12, 12),
            arena(source, "shop-side-offset", 5, 1, 12), arena(source, "crafter-offset", -3, -12, 12),
            arena(source, "emerald-spread", 6, 2, 20), arena(source, "spectator-height", 8, 3, 30),
            arena(source, "spawn-radius", 1, 0, 4),
            arena(source, "shop-radius", 2, 1, 4), arena(source, "generator-radius", 1, 1, 4),
            arena(source, "border-padding", 24, 4, 64), arena(source, "blocks-per-tick", 768, 64, 2048)
        );
        int bedsAt = integer(source, "sudden-death-seconds", 1320, 1, 3600);
        int dragonsAt = integer(source, "dragons-seconds", 1440, bedsAt, 5400);
        var utility = new Utility(
            (double) integer(source, "utility.fireball-speed-percent", 130, 10, 300) / 100,
            integer(source, "utility.fireball-yield", 2, 1, 8), integer(source, "utility.tnt-fuse-ticks", 60, 1, 200),
            integer(source, "utility.tnt-yield", 4, 1, 8), integer(source, "utility.milk-seconds", 30, 1, 120),
            integer(source, "utility.bridge-egg-ticks", 24, 1, 60), integer(source, "utility.tower-height", 5, 2, 8),
            integer(source, "utility.tower-radius", 1, 1, 2)
        );
        var eggs = mode.eggWars() ? EggRules.load(source) : null;
        var diamond = supply(source, "diamond", false);
        var emerald = supply(source, "emerald", false);
        if (eggs != null) {
            if (eggs.publicPrices().size() + 1 != diamond.intervals().size()
                || eggs.publicPrices().size() + 1 != emerald.intervals().size())
                throw new IllegalArgumentException("Egg Wars needs a price for each public generator upgrade");
            diamond = new Supply(diamond.intervals(), List.of(), diamond.cap());
            emerald = new Supply(emerald.intervals(), List.of(), emerald.cap());
        }
        return new BedWarsSettings(mode, minimum, capacity, countdown, layout,
            integer(source, "respawn-seconds", 5, 1, 60), integer(source, "respawn-protection-seconds", 3, 0, 15),
            bedsAt, dragonsAt, integer(source, "dragon-attack-seconds", 8, 2, 60),
            integer(source, "time-limit-seconds", 1740, dragonsAt + 1, 7200),
            integer(source, "shout-cooldown-seconds", 15, 0, 60), integer(source, "trap-queue-size", 3, 1, 9),
            integer(source, "trap-trigger-radius", 9, 1, 32), supply(source, "iron", true),
            supply(source, "gold", true), supply(source, "forge-emerald", true),
            diamond, emerald, utility, eggs == null ? select(source, today) : mutator(source, "eggwars"), eggs);
    }

    private static Supply supply(GameSettings source, String id, boolean forge) {
        String path = "bedwars." + id + ".";
        var values = source.defaults();
        var intervals = values.getIntegerList(path + (forge ? "forge-seconds" : "seconds"));
        var tiers = values.getIntegerList(path + "tier-at");
        if (!forge && (intervals.stream().anyMatch(value -> value == 0) || tiers.size() + 1 != intervals.size())) {
            throw new IllegalArgumentException("Invalid public generator tiers for " + id);
        }
        return new Supply(intervals, tiers, integer(source, id + ".cap", 8, 1, 128));
    }

    static Mutator select(GameSettings source, LocalDate today) {
        String choice = source.string("bedwars.mutator", "weekly");
        if (choice.equals("weekly")) {
            var rotation = source.defaults().getStringList("bedwars.rotation");
            if (rotation.isEmpty()) return new Mutator("none", "none", 1, 0, null, null);
            var epoch = LocalDate.parse(source.string("bedwars.mutator-epoch", "2026-11-30"));
            long week = Math.floorDiv(ChronoUnit.DAYS.between(epoch, today), 7);
            choice = rotation.get(Math.floorMod(week, rotation.size()));
        }
        return mutator(source, choice);
    }

    private static Mutator mutator(GameSettings source, String choice) {
        if (choice.equals("none")) return new Mutator(choice, choice, 1, 0, null, null);
        var config = source.defaults().getConfigurationSection("bedwars.mutators." + choice);
        if (config == null) throw new IllegalArgumentException("Unknown Bed Wars mutator " + choice);
        var vaults = config.isSet("vault-distance") ? vaults(config) : null;
        var forge = config.isSet("craft-seconds") ? new Forge(
            Math.clamp(config.getInt("craft-seconds"), 1, 60), material(config, "material"),
            Math.clamp(config.getInt("ingredient-count"), 1, 64), material(config, "result")
        ) : null;
        return new Mutator(choice, config.getString("shop-group", choice), Math.clamp(config.getDouble("fall-multiplier", 1), 0, 1),
            Math.max(0, config.getInt("shop-unlock-seconds")), vaults, forge);
    }

    private static Vaults vaults(ConfigurationSection config) {
        var key = NamespacedKey.fromString(config.getString("loot-table", "minecraft:chests/trial_chambers/reward_ominous"));
        var section = config.getConfigurationSection("rewards");
        if (key == null || section == null || section.getKeys(false).isEmpty()) {
            throw new IllegalArgumentException("Bed Wars vaults require a loot table and at least one reward");
        }
        var rewards = section.getKeys(false).stream().map(id -> {
            Material material = Material.matchMaterial(id);
            int amount = section.getInt(id);
            if (material == null || !material.isItem() || material.isAir() || amount < 1 || amount > material.getMaxStackSize()) {
                throw new IllegalArgumentException("Invalid Bed Wars vault reward " + id);
            }
            return new Reward(material, amount);
        }).toList();
        return new Vaults(Math.clamp(config.getInt("vault-distance"), 1, 16),
            Math.clamp(config.getInt("count", 2), 1, 4), key, rewards);
    }

    static Material material(ConfigurationSection section, String key) {
        String value = section.getString(key, "");
        Material result = Material.matchMaterial(value);
        if (result == null || result.isAir()) throw new IllegalArgumentException("Invalid material at " + section.getCurrentPath() + "." + key);
        return result;
    }

    private static int arena(GameSettings source, String key, int fallback, int min, int max) {
        return integer(source, "arena." + key, fallback, min, max);
    }

    private static int integer(GameSettings source, String key, int fallback, int min, int max) {
        return source.integer("bedwars." + key, fallback, min, max);
    }
}
