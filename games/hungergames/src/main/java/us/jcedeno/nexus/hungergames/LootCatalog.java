package us.jcedeno.nexus.hungergames;

import java.util.*;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

final class LootCatalog {
    record Item(Material material, Enchantment enchant) {}
    record Parcel(Material material, int amount, int price) {}
    private final Map<ArenaPlan.Tier, LootRoll<Item>> tables = new EnumMap<>(ArenaPlan.Tier.class);
    final List<Parcel> parcels;

    LootCatalog(ConfigurationSection yaml) {
        for (var tier : ArenaPlan.Tier.values()) {
            String key = tier.name().toLowerCase(Locale.ROOT);
            List<Integer> rolls = yaml.getIntegerList(key + ".rolls");
            List<LootRoll.Entry<Item>> entries = new ArrayList<>();
            for (var row : yaml.getMapList(key + ".items")) {
                Material mat = material(row);
                var enchant = row.containsKey("enchant") ? Objects.requireNonNull(RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT).get(
                    NamespacedKey.minecraft((String) row.get("enchant"))), "Unknown enchantment") : null;
                if (enchant != null && !enchant.canEnchantItem(ItemStack.of(mat)))
                    throw new IllegalArgumentException("Incompatible enchantment on " + mat);
                var amounts = range(row.get("amount"), 1, mat.getMaxStackSize(), 1);
                var levels = range(row.get("levels"), 0, enchant == null ? 0 : enchant.getMaxLevel(), 0);
                entries.add(new LootRoll.Entry<>(new Item(mat, enchant), (int)row.get("weight"),
                    amounts[0], amounts[1], levels[0], levels[1]));
            }
            tables.put(tier, new LootRoll<>(rolls.get(0), rolls.get(1), entries));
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

    private static int[] range(Object raw, int min, int max, int fallback) {
        if (raw == null) return new int[]{fallback, fallback};
        if (raw instanceof List<?> list && list.size() == 2 && list.get(0) instanceof Integer a &&
            list.get(1) instanceof Integer b && a >= min && a <= b && b <= max) return new int[]{a, b};
        throw new IllegalArgumentException("Invalid loot range " + raw);
    }

    void fill(Inventory inventory, ArenaPlan.Tier tier, long seed) {
        Random random = new Random(seed);
        var slots = new ArrayList<Integer>();
        for (int i = 0; i < inventory.getSize(); i++) slots.add(i);
        Collections.shuffle(slots, random);
        inventory.clear();
        int index = 0;
        for (var drop : tables.get(tier).roll(random)) {
            var item = ItemStack.of(drop.item().material(), drop.amount());
            if (drop.level() > 0) item.addEnchantment(drop.item().enchant(), drop.level());
            inventory.setItem(slots.get(index++), item);
        }
    }
}
