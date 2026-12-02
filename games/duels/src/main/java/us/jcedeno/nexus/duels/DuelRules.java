package us.jcedeno.nexus.duels;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.random.RandomGenerator;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.potion.PotionType;
import us.jcedeno.nexus.core.status.ServerContext;
import us.jcedeno.nexus.game.loot.ItemRoll;

record DuelRules(String mode, int arenas, int blockBudget, int viewDistance, int simulationDistance,
                 int countdown, int roundBreak, int celebration,
                 int challengeLifetime, int viewerLifetime, int arrivalLifetime, int comboWindow, int killCredit,
                 int resultFlush, String defaultKit, List<String> rotation, List<Season> seasons,
                 Mutator friday, List<Style> styles, Map<String, Kit> kits) {
    enum Objective { ELIMINATION, RING_OUT, HITS }
    record Style(Material floor, Material accent, Material wall) {}
    record Season(LocalDate start, LocalDate end, List<String> kits) {
        boolean includes(LocalDate day) { return !day.isBefore(start) && day.isBefore(end); }
    }
    record Mutator(double gravity, double knockback, int charges) {
        static final Mutator NONE = new Mutator(1, 1, 0);
    }

    record Kit(String id, Objective objective, int hitsToWin, boolean bridge, boolean hunger, boolean regeneration,
               boolean building, boolean fluids, boolean crystals, int hitDelay, double attackSpeed,
               double horizontal, double vertical, int timeLimit, int bestOf, Map<Integer, Stack> items,
               Stack fill, List<Material> armor, Material offhand, Set<Material> blocks) {
        ItemStack[] loadout() {
            var result = new ItemStack[36];
            if (fill != null) Arrays.setAll(result, ignored -> fill.create());
            items.forEach((slot, stack) -> result[slot] = stack.create());
            return result;
        }

        boolean allowsPlacement(Material material) {
            return (building || crystals) && blocks.contains(material);
        }
    }

    record Stack(ItemRoll item, PotionType potion) {
        ItemStack create() {
            ItemStack stack = item.roll(RandomGenerator.getDefault());
            if (potion != null) stack.editMeta(PotionMeta.class, meta -> meta.setBasePotionType(potion));
            return stack;
        }

        static Stack read(ConfigurationSection section) {
            if (section == null) return null;
            ItemRoll item = ItemRoll.read(section);
            String potion = section.getString("potion");
            var type = potion == null ? null : PotionType.valueOf(potion.toUpperCase(Locale.ROOT));
            if (type != null && !Set.of(Material.POTION, Material.SPLASH_POTION, Material.LINGERING_POTION).contains(item.material()))
                throw new IllegalArgumentException("Potion type requires a potion item: " + section.getCurrentPath());
            return new Stack(item, type);
        }
    }

    static DuelRules read(ConfigurationSection yaml, ServerContext server) {
        String mode = server.setting("game.mode").orElse(yaml.getString("game.mode", "casual"));
        if (!Set.of("casual", "ranked").contains(mode)) throw new IllegalArgumentException("Invalid Duels mode " + mode);
        var defaults = Objects.requireNonNull(yaml.getConfigurationSection("kit-defaults"));
        var kitConfig = Objects.requireNonNull(yaml.getConfigurationSection("kits"));
        Map<String, Kit> kits = new LinkedHashMap<>();
        for (String id : kitConfig.getKeys(false)) {
            if (!id.matches("[a-z][a-z_0-9]{0,24}")) throw new IllegalArgumentException("Invalid kit ID " + id);
            kits.put(id, readKit(id, kitConfig.getConfigurationSection(id), defaults));
        }
        var duels = Objects.requireNonNull(yaml.getConfigurationSection("duels"));
        var styleConfig = Objects.requireNonNull(duels.getConfigurationSection("arena-styles"));
        var styles = styleConfig.getKeys(false).stream().map(styleConfig::getConfigurationSection)
            .map(style -> new Style(solid(style.getString("floor")), solid(style.getString("accent")), solid(style.getString("wall"))))
            .toList();
        if (styles.isEmpty()) throw new IllegalArgumentException("At least one arena style is required");
        String defaultKit = setting(server, duels, "default-kit");
        var rotation = List.copyOf(duels.getStringList("featured-kits"));
        if (!kits.containsKey(defaultKit) || !kits.keySet().containsAll(rotation)) throw new IllegalArgumentException("Unknown featured kit");
        var seasons = readSeasons(duels.getConfigurationSection("featured-seasons"), kits.keySet());
        int viewDistance = integer(server, duels, "view-distance", 3, 12);
        return new DuelRules(mode, integer(server, duels, "arenas", 1, 32),
            integer(server, duels, "blocks-per-tick", 64, 4096), viewDistance,
            integer(server, duels, "simulation-distance", 3, viewDistance), ticks(server, duels, "countdown-seconds", 10),
            ticks(server, duels, "round-break-seconds", 10), ticks(server, duels, "celebration-seconds", 10),
            ticks(server, duels, "challenge-seconds", 120), ticks(server, duels, "viewer-seconds", 600),
            ticks(server, duels, "arrival-seconds", 30), ticks(server, duels, "combo-window-seconds", 30),
            ticks(server, duels, "kill-credit-seconds", 30), integer(server, duels, "result-flush-seconds", 0, 120),
            defaultKit, rotation, seasons, new Mutator(scale(duels.getDouble("friday.gravity-scale")), scale(duels.getDouble("friday.knockback-scale")),
                bound(duels.getInt("friday.wind-charges"), 0, 64, "friday.wind-charges")),
            styles, Collections.unmodifiableMap(kits));
    }

    Kit featured(Instant instant) {
        if (mode.equals("ranked")) return kits.get(defaultKit);
        LocalDate day = instant.atZone(ZoneOffset.UTC).toLocalDate();
        for (Season season : seasons) {
            if (!season.includes(day)) continue;
            long week = (day.toEpochDay() - season.start().toEpochDay()) / 7;
            return kits.get(season.kits().get(Math.floorMod(week, season.kits().size())));
        }
        long week = Math.floorDiv(day.toEpochDay() + 3, 7);
        return kits.get(rotation.isEmpty() ? defaultKit : rotation.get(Math.floorMod(week, rotation.size())));
    }

    Mutator mutator(Instant instant, boolean ranked) {
        return !ranked && instant.atZone(ZoneOffset.UTC).getDayOfWeek() == DayOfWeek.FRIDAY ? friday : Mutator.NONE;
    }

    private static List<Season> readSeasons(ConfigurationSection yaml, Set<String> kits) {
        if (yaml == null) return List.of();
        var seasons = new ArrayList<Season>();
        for (String id : yaml.getKeys(false)) {
            var row = yaml.getConfigurationSection(id);
            var start = LocalDate.parse(row.getString("start"));
            var end = LocalDate.parse(row.getString("end"));
            var featured = row.getStringList("kits");
            if (!start.isBefore(end) || featured.isEmpty() || !kits.containsAll(featured)
                || seasons.stream().anyMatch(season -> start.isBefore(season.end()) && season.start().isBefore(end)))
                throw new IllegalArgumentException("Invalid or overlapping Duels featured season " + id);
            seasons.add(new Season(start, end, List.copyOf(featured)));
        }
        return List.copyOf(seasons);
    }

    private static Kit readKit(String id, ConfigurationSection node, ConfigurationSection defaults) {
        var items = new TreeMap<Integer, Stack>();
        var slots = node.getConfigurationSection("items");
        if (slots != null) for (String slot : slots.getKeys(false)) {
            int index = bound(Integer.parseInt(slot), 0, 35, "item slot");
            items.put(index, Objects.requireNonNull(Stack.read(slots.getConfigurationSection(slot))));
        }
        var armor = node.getStringList("armor").stream().map(DuelRules::material).toList();
        if (!armor.isEmpty() && armor.size() != 4) throw new IllegalArgumentException("Expected four armor items for " + id);
        var blocks = EnumSet.noneOf(Material.class);
        items.values().stream().map(stack -> stack.item().material())
            .filter(type -> type.isBlock() && type.isSolid()).forEach(blocks::add);
        int rounds = bound(node.getInt("best-of", defaults.getInt("best-of")), 1, 9, "best-of");
        if (rounds % 2 == 0) throw new IllegalArgumentException("best-of must be odd");
        String offhand = node.getString("offhand");
        return new Kit(id, Objective.valueOf(node.getString("objective", "elimination").toUpperCase(Locale.ROOT)),
            bound(node.getInt("hits-to-win", 100), 1, 500, "hits-to-win"), node.getBoolean("bridge"),
            node.getBoolean("hunger", defaults.getBoolean("hunger")),
            node.getBoolean("regeneration", defaults.getBoolean("regeneration")),
            node.getBoolean("building", defaults.getBoolean("building")),
            node.getBoolean("fluids", defaults.getBoolean("fluids")),
            node.getBoolean("crystals", defaults.getBoolean("crystals")),
            bound(node.getInt("hit-delay", defaults.getInt("hit-delay")), 0, 40, "hit-delay"),
            positiveAttackSpeed(node.getDouble("attack-speed", defaults.getDouble("attack-speed"))),
            scale(node.getDouble("horizontal-knockback", defaults.getDouble("horizontal-knockback"))),
            scale(node.getDouble("vertical-knockback", defaults.getDouble("vertical-knockback"))),
            20 * bound(node.getInt("time-limit-seconds", defaults.getInt("time-limit-seconds")), 1, 900, "time-limit-seconds"),
            rounds, Collections.unmodifiableMap(items), Stack.read(node.getConfigurationSection("fill")), armor,
            offhand == null ? Material.AIR : material(offhand), Set.copyOf(blocks));
    }

    private static String setting(ServerContext server, ConfigurationSection section, String key) {
        return server.setting("duels." + key).orElseGet(() -> section.getString(key));
    }

    private static int ticks(ServerContext server, ConfigurationSection section, String key, int max) {
        return 20 * integer(server, section, key, 1, max);
    }

    private static int integer(ServerContext server, ConfigurationSection section, String key, int min, int max) {
        return bound(Integer.parseInt(setting(server, section, key)), min, max, key);
    }

    private static int bound(int value, int min, int max, String name) {
        if (value < min || value > max) throw new IllegalArgumentException(name + " must be " + min + "–" + max);
        return value;
    }

    private static double positiveAttackSpeed(double value) {
        if (!(value > 0 && value <= 1024)) throw new IllegalArgumentException("Invalid kit attack speed");
        return value;
    }

    private static double scale(double value) {
        if (!(value > 0 && value <= 4)) throw new IllegalArgumentException("Expected multiplier in (0, 4]");
        return value;
    }

    private static Material material(String value) {
        return Objects.requireNonNull(Material.matchMaterial(value), "Unknown material " + value);
    }

    private static Material solid(String value) {
        var material = material(value);
        if (!material.isBlock() || !material.isSolid()) throw new IllegalArgumentException("Expected a solid block: " + value);
        return material;
    }
}
