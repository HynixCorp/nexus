package us.jcedeno.nexus.kitpvp;

import static us.jcedeno.nexus.game.loot.LootTable.section;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.bukkit.configuration.ConfigurationSection;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.kit.Kit;
import us.jcedeno.nexus.game.kit.KitRegistry;
import us.jcedeno.nexus.game.loot.ItemRoll;

record KitRules(int protectionSeconds, int combatSeconds, int opponentSeconds,
                Streaks streaks, Map<String, Loadout> kits, String defaultKit,
                int rotationSeconds, int pulseTicks, List<ArenaEvent> events) {
    record Loadout(Kit kit, List<Integer> levels, int appearanceKills) {
        String id() { return kit.id(); }
        String stat() { return "kit_" + id() + "_kills"; }
        boolean hasAppearance(long kills) { return kills >= appearanceKills; }
        int level(long kills) { return 1 + (int) levels.stream().filter(value -> kills >= value).count(); }
    }

    record Streaks(int bountyThreshold, Map<Integer, List<ItemRoll>> milestones, List<ItemRoll> bountyItems) {
        List<ItemRoll> reward(int streak) { return milestones.getOrDefault(streak, List.of()); }
        boolean bounty(int streak) { return streak >= bountyThreshold; }
    }

    record ArenaEvent(String id, List<ItemRoll> items, int levitationTicks) {}

    static KitRules load(ConfigurationSection config, GameSettings settings) {
        var root = section(config, "kitpvp");
        var templates = section(root, "kits");
        var kits = new LinkedHashMap<String, Loadout>();
        for (Kit kit : new KitRegistry(templates).all()) {
            String id = kit.id();
            if (!id.matches("[a-z][a-z0-9_]{0,19}")) throw new IllegalArgumentException("Invalid kit id " + id);
            var node = section(templates, id);
            var levels = node.getIntegerList("mastery-kills").stream().distinct().sorted().toList();
            int appearance = node.getInt("appearance-unlock-kills", 25);
            if (appearance < 1 || levels.stream().anyMatch(level -> level < 1)) {
                throw new IllegalArgumentException("Invalid KitPvP mastery requirements for " + id);
            }
            if (kit.items().isEmpty()) throw new IllegalArgumentException("Empty kit " + id);
            var items = java.util.stream.Stream.concat(kit.items().values().stream(), kit.armor().values().stream());
            if (items.anyMatch(item -> item.amount().min() != item.amount().max()
                || item.enchants().values().stream().anyMatch(level -> level.min() != level.max()))) {
                throw new IllegalArgumentException("KitPvP loadouts must use fixed gear: " + id);
            }
            kits.put(id, new Loadout(kit, levels, appearance));
        }
        String defaultKit = root.getString("default-kit", "classic");
        if (!kits.containsKey(defaultKit) || kits.size() > 28) throw new IllegalArgumentException("Invalid KitPvP kit list");
        var rewards = section(root, "streak-rewards");
        var milestones = new TreeMap<Integer, List<ItemRoll>>();
        for (String key : rewards.getKeys(false)) {
            int streak = Integer.parseInt(key);
            var items = items(rewards, key);
            if (streak < 1 || items.isEmpty()) throw new IllegalArgumentException("Invalid streak reward " + key);
            milestones.put(streak, items);
        }
        var events = section(root, "events");
        var rotation = events.getKeys(false).stream().sorted(Comparator.naturalOrder()).map(id -> {
            var event = section(events, id);
            int levitation = event.getInt("levitation-ticks", 0);
            if (levitation < 0 || levitation > 100) throw new IllegalArgumentException("Invalid levitation for " + id);
            return new ArenaEvent(id, items(event, "items"), levitation);
        }).toList();
        return new KitRules(
            settings.integer("kitpvp.spawn-protection-seconds", 3, 0, 15),
            settings.integer("kitpvp.combat-log-seconds", 12, 1, 60),
            settings.integer("kitpvp.opponent-cooldown-seconds", 600, 60, 21_600),
            new Streaks(settings.integer("kitpvp.bounty-streak", 5, 1, 100), Map.copyOf(milestones),
                items(root, "bounty-items")),
            java.util.Collections.unmodifiableMap(kits), defaultKit,
            settings.integer("kitpvp.event-rotation-seconds", 3600, 10, 86_400),
            settings.integer("kitpvp.event-pulse-ticks", 100, 20, 600), rotation);
    }

    private static List<ItemRoll> items(ConfigurationSection section, String path) {
        return section.getMapList(path).stream().map(raw -> {
            var config = new org.bukkit.configuration.MemoryConfiguration();
            raw.forEach((key, value) -> config.set((String) key, value));
            return ItemRoll.read(config);
        }).toList();
    }
}
