package us.jcedeno.nexus.skywars;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.random.RandomGenerator;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.inventory.meta.ArmorMeta;
import org.bukkit.inventory.meta.trim.ArmorTrim;
import org.bukkit.NamespacedKey;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.inventory.Inventory;
import us.jcedeno.nexus.game.loot.IntRange;
import us.jcedeno.nexus.game.loot.ItemRoll;
import us.jcedeno.nexus.game.loot.WeightedPool;
import us.jcedeno.nexus.game.world.IslandLayout.Tier;
import us.jcedeno.nexus.skywars.SkyWarsSettings.LootMode;

/** Loads the active normal or insane chest tables and fills single-chest inventories. */
final class SkyWarsLoot {
    private static final int CHEST_SLOTS = 27;
    private record Entry(ItemRoll item, ArmorTrim trim) {
        static Entry read(Map<?, ?> row) {
            var item = ItemSpec.read(row);
            if (!(row.get("trim") instanceof Map<?, ?> trim)) return new Entry(item, null);
            var registries = RegistryAccess.registryAccess();
            var material = registries.getRegistry(RegistryKey.TRIM_MATERIAL).get(NamespacedKey.minecraft(trim.get("material").toString()));
            var pattern = registries.getRegistry(RegistryKey.TRIM_PATTERN).get(NamespacedKey.minecraft(trim.get("pattern").toString()));
            if (material == null || pattern == null || !(org.bukkit.inventory.ItemStack.of(item.material()).getItemMeta() instanceof ArmorMeta)) {
                throw new IllegalArgumentException("Invalid armor trim " + row);
            }
            return new Entry(item, new ArmorTrim(material, pattern));
        }
    }
    private record Table(List<Entry> guaranteed, WeightedPool<Entry> pool, IntRange rolls) {}
    private final Map<Tier, Table> tables = new EnumMap<>(Tier.class);

    SkyWarsLoot(ConfigurationSection yaml, LootMode mode) {
        for (Tier tier : Tier.values()) {
            String key = mode.name().toLowerCase(Locale.ROOT) + "." + tier.name().toLowerCase(Locale.ROOT);
            var section = yaml.getConfigurationSection(key);
            if (section == null) {
                throw new IllegalArgumentException("Missing loot table " + key);
            }
            var guaranteed = section.getMapList("guaranteed").stream().map(Entry::read).toList();
            var pool = new ArrayList<WeightedPool.Entry<Entry>>();
            for (Map<?, ?> entry : section.getMapList("pool")) {
                Object weight = entry.containsKey("weight") ? entry.get("weight") : 1;
                pool.add(new WeightedPool.Entry<>(Entry.read(entry), Integer.parseInt(weight.toString())));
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
        for (Entry entry : items) {
            int slot = slots.remove(random.nextInt(slots.size()));
            var item = entry.item().rollOrdered(random);
            if (entry.trim() != null) item.editMeta(ArmorMeta.class, meta -> meta.setTrim(entry.trim()));
            inventory.setItem(slot, item);
        }
    }
}
