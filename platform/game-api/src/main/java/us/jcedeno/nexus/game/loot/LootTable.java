package us.jcedeno.nexus.game.loot;

import java.util.*;
import java.util.random.RandomGenerator;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.inventory.ItemStack;

/** Named tiers with weighted items, inclusive stack/enchantment ranges and rolls per chest. */
public final class LootTable {
    public record Tier(IntRange rolls, WeightedPool<ItemRoll> entries) {
        public List<ItemStack> roll(RandomGenerator random) {
            int count = rolls.sample(random);
            var items = new ArrayList<ItemStack>(count);
            for (int i = 0; i < count; i++) items.add(entries.draw(random).roll(random));
            return items;
        }
    }
    private final Map<String, Tier> tiers;
    private final WeightedPool<String> distribution;

    public LootTable(ConfigurationSection tiersNode) {
        var parsed = new HashMap<String, Tier>();
        var weights = new ArrayList<WeightedPool.Entry<String>>();
        for (String id : tiersNode.getKeys(false)) {
            var node = section(tiersNode, id);
            var items = section(node, "items");
            var entries = new ArrayList<WeightedPool.Entry<ItemRoll>>();
            for (String key : items.getKeys(false)) {
                var item = section(items, key);
                entries.add(new WeightedPool.Entry<>(ItemRoll.read(item), item.getInt("weight", 1)));
            }
            parsed.put(id, new Tier(IntRange.read(node, "rolls", 1, 0, 54), new WeightedPool<>(entries)));
            weights.add(new WeightedPool.Entry<>(id, node.getInt("weight", 1)));
        }
        tiers = Map.copyOf(parsed);
        distribution = new WeightedPool<>(weights);
    }

    public static ConfigurationSection section(ConfigurationSection node, String key) {
        return Objects.requireNonNull(node.getConfigurationSection(key), () -> "Expected mapping " + node.getCurrentPath() + "." + key);
    }

    public List<ItemStack> roll(String tier, RandomGenerator random) {
        var pool = tiers.get(tier);
        if (pool == null) throw new IllegalArgumentException("Unknown tier " + tier);
        return pool.roll(random);
    }

    public List<ItemStack> roll(RandomGenerator random) { return roll(distribution.draw(random), random); }
}
