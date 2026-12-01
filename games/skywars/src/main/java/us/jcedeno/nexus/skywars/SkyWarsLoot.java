package us.jcedeno.nexus.skywars;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.random.RandomGenerator;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.inventory.Inventory;
import us.jcedeno.nexus.game.loot.IntRange;
import us.jcedeno.nexus.game.loot.ItemRoll;
import us.jcedeno.nexus.game.loot.WeightedPool;
import us.jcedeno.nexus.game.world.IslandLayout.Tier;
import us.jcedeno.nexus.skywars.SkyWarsSettings.LootMode;

/** Loads the active normal or insane chest tables and fills single-chest inventories. */
final class SkyWarsLoot {
    private static final int CHEST_SLOTS = 27;
    private record Table(List<ItemRoll> guaranteed, WeightedPool<ItemRoll> pool, IntRange rolls) {}
    private final Map<Tier, Table> tables = new EnumMap<>(Tier.class);

    SkyWarsLoot(ConfigurationSection yaml, LootMode mode) {
        for (Tier tier : Tier.values()) {
            String key = mode.name().toLowerCase(Locale.ROOT) + "." + tier.name().toLowerCase(Locale.ROOT);
            var section = yaml.getConfigurationSection(key);
            if (section == null) {
                throw new IllegalArgumentException("Missing loot table " + key);
            }
            var guaranteed = section.getMapList("guaranteed").stream().map(ItemSpec::read).toList();
            var pool = new ArrayList<WeightedPool.Entry<ItemRoll>>();
            for (Map<?, ?> entry : section.getMapList("pool")) {
                Object weight = entry.containsKey("weight") ? entry.get("weight") : 1;
                pool.add(new WeightedPool.Entry<>(ItemSpec.read(entry), Integer.parseInt(weight.toString())));
            }
            var rolls = ItemSpec.readRange(section.getString("rolls", "1"));
            if (rolls.max() > pool.size() || guaranteed.size() + rolls.max() > CHEST_SLOTS) {
                throw new IllegalArgumentException("Too few entries or too many items in loot table " + key);
            }
            tables.put(tier, new Table(guaranteed, new WeightedPool<>(pool), rolls));
        }
    }

    void fill(Tier tier, Inventory inventory, RandomGenerator random) {
        inventory.clear();
        Table table = tables.get(tier);
        var items = new ArrayList<>(table.guaranteed());
        items.addAll(table.pool().drawWithoutReplacement(table.rolls().sample(random), random));
        var slots = new ArrayList<Integer>(inventory.getSize());
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            slots.add(slot);
        }
        for (ItemRoll item : items) {
            inventory.setItem(slots.remove(random.nextInt(slots.size())), item.rollOrdered(random));
        }
    }
}
