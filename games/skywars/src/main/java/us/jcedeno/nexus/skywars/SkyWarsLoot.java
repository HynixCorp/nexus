package us.jcedeno.nexus.skywars;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.random.RandomGenerator;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.inventory.Inventory;
import us.jcedeno.nexus.skywars.ArenaLayout.Tier;
import us.jcedeno.nexus.skywars.LootRoller.Table;
import us.jcedeno.nexus.skywars.LootRoller.Weighted;
import us.jcedeno.nexus.skywars.SkyWarsSettings.LootMode;

/** Loads the active normal or insane chest tables and fills single-chest inventories. */
final class SkyWarsLoot {
    private static final int CHEST_SLOTS = 27;
    private final Map<Tier, Table<ItemSpec>> tables = new EnumMap<>(Tier.class);

    SkyWarsLoot(ConfigurationSection yaml, LootMode mode) {
        for (Tier tier : Tier.values()) {
            String key = mode.name().toLowerCase(Locale.ROOT) + "." + tier.name().toLowerCase(Locale.ROOT);
            var section = yaml.getConfigurationSection(key);
            if (section == null) {
                throw new IllegalArgumentException("Missing loot table " + key);
            }
            var guaranteed = section.getMapList("guaranteed").stream().map(ItemSpec::read).toList();
            var pool = new ArrayList<Weighted<ItemSpec>>();
            for (Map<?, ?> entry : section.getMapList("pool")) {
                Object weight = entry.containsKey("weight") ? entry.get("weight") : 1;
                pool.add(new Weighted<>(ItemSpec.read(entry), Integer.parseInt(weight.toString())));
            }
            var rolls = ItemSpec.readRange(section.getString("rolls", "1"));
            if (rolls.max() > pool.size() || guaranteed.size() + rolls.max() > CHEST_SLOTS) {
                throw new IllegalArgumentException("Too few entries or too many items in loot table " + key);
            }
            tables.put(tier, new Table<>(guaranteed, pool, rolls));
        }
    }

    void fill(Tier tier, Inventory inventory, RandomGenerator random) {
        inventory.clear();
        List<ItemSpec> items = tables.get(tier).select(random);
        var slots = new ArrayList<Integer>(inventory.getSize());
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            slots.add(slot);
        }
        for (ItemSpec item : items) {
            inventory.setItem(slots.remove(random.nextInt(slots.size())), item.roll(random));
        }
    }
}
