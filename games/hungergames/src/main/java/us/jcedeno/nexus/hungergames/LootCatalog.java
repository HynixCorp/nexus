package us.jcedeno.nexus.hungergames;

import java.util.*;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.game.loot.IntRange;
import us.jcedeno.nexus.game.loot.ItemRoll;
import us.jcedeno.nexus.game.loot.LootTable;
import us.jcedeno.nexus.game.loot.WeightedPool;

final class LootCatalog {
    record Parcel(Material material, int amount, int price) {}
    private final Map<ArenaPlan.Tier, LootTable.Tier> tables = new EnumMap<>(ArenaPlan.Tier.class);
    final List<Parcel> parcels;

    LootCatalog(ConfigurationSection yaml) {
        for (var tier : ArenaPlan.Tier.values()) {
            String key = tier.name().toLowerCase(Locale.ROOT);
            List<Integer> rolls = yaml.getIntegerList(key + ".rolls");
            List<WeightedPool.Entry<ItemRoll>> entries = new ArrayList<>();
            for (var row : yaml.getMapList(key + ".items")) {
                Material mat = material(row);
                var enchant = row.containsKey("enchant") ? Objects.requireNonNull(RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT).get(
                    NamespacedKey.minecraft((String) row.get("enchant"))), "Unknown enchantment") : null;
                if (enchant != null && !enchant.canEnchantItem(ItemStack.of(mat)))
                    throw new IllegalArgumentException("Incompatible enchantment on " + mat);
                var amounts = range(row.get("amount"), 1, mat.getMaxStackSize(), 1);
                var levels = range(row.get("levels"), 0, enchant == null ? 0 : enchant.getMaxLevel(), 0);
                var item = new ItemRoll(mat, amounts, enchant == null ? Map.of() : Map.of(enchant, levels));
                entries.add(new WeightedPool.Entry<>(item, (int) row.get("weight")));
            }
            if (rolls.size() != 2 || rolls.getFirst() < 1 || rolls.getLast() > 27)
                throw new IllegalArgumentException("Invalid loot rolls for " + key);
            tables.put(tier, new LootTable.Tier(new IntRange(rolls.getFirst(), rolls.getLast()), new WeightedPool<>(entries)));
        }
        parcels = yaml.getMapList("sponsors").stream().map(row -> {
            Material mat = material(row);
            int amount = (int)row.get("amount"), price = (int)row.get("price");
            if (amount < 1 || amount > mat.getMaxStackSize() || price < 1)
                throw new IllegalArgumentException("Invalid sponsor parcel " + mat);
            return new Parcel(mat, amount, price);
        }).toList();
        if (parcels.isEmpty() || parcels.size() > 54) throw new IllegalArgumentException("Expected 1..54 parcels");
    }

    private static Material material(Map<?, ?> row) {
        Material mat = Objects.requireNonNull(Material.matchMaterial((String)row.get("material")), "Unknown material");
        if (!mat.isItem() || mat.isAir()) throw new IllegalArgumentException("Invalid item " + mat);
        return mat;
    }

    private static IntRange range(Object raw, int min, int max, int fallback) {
        if (raw == null) return new IntRange(fallback, fallback);
        if (raw instanceof List<?> list && list.size() == 2 && list.get(0) instanceof Integer a &&
            list.get(1) instanceof Integer b && a >= min && a <= b && b <= max) return new IntRange(a, b);
        throw new IllegalArgumentException("Invalid loot range " + raw);
    }

    void fill(Inventory inventory, ArenaPlan.Tier tier, long seed) {
        Random random = new Random(seed);
        var slots = new ArrayList<Integer>();
        for (int i = 0; i < inventory.getSize(); i++) slots.add(i);
        Collections.shuffle(slots, random);
        inventory.clear();
        int index = 0;
        for (var stack : tables.get(tier).roll(random)) {
            inventory.setItem(slots.get(index++), stack);
        }
    }
}
