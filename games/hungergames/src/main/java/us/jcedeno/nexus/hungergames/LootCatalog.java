package us.jcedeno.nexus.hungergames;

import java.util.*;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ArmorMeta;
import org.bukkit.inventory.meta.trim.ArmorTrim;
import us.jcedeno.nexus.game.loot.IntRange;
import us.jcedeno.nexus.game.loot.ItemRoll;
import us.jcedeno.nexus.game.loot.WeightedPool;

final class LootCatalog {
    record Parcel(Material material, int amount, int price) {}
    private record Entry(ItemRoll item, ArmorTrim trim) {}
    private record Table(IntRange rolls, WeightedPool<Entry> pool) {}
    private final Map<ArenaPlan.Tier, Table> tables = new EnumMap<>(ArenaPlan.Tier.class);
    final List<Parcel> parcels;

    LootCatalog(ConfigurationSection yaml) {
        for (var tier : ArenaPlan.Tier.values()) {
            String key = tier.name().toLowerCase(Locale.ROOT);
            List<Integer> rolls = yaml.getIntegerList(key + ".rolls");
            List<WeightedPool.Entry<Entry>> entries = new ArrayList<>();
            for (var row : yaml.getMapList(key + ".items")) {
                Material mat = material(row);
                var enchant = row.containsKey("enchant") ? Objects.requireNonNull(RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT).get(
                    NamespacedKey.minecraft((String) row.get("enchant"))), "Unknown enchantment") : null;
                if (enchant != null && !enchant.canEnchantItem(ItemStack.of(mat)))
                    throw new IllegalArgumentException("Incompatible enchantment on " + mat);
                var amounts = range(row.get("amount"), 1, mat.getMaxStackSize(), 1);
                var levels = range(row.get("levels"), 0, enchant == null ? 0 : enchant.getMaxLevel(), 0);
                var item = new ItemRoll(mat, amounts, enchant == null ? Map.of() : Map.of(enchant, levels));
                entries.add(new WeightedPool.Entry<>(new Entry(item, trim(row, mat)), (int) row.get("weight")));
            }
            if (rolls.size() != 2 || rolls.getFirst() < 1 || rolls.getLast() > 27)
                throw new IllegalArgumentException("Invalid loot rolls for " + key);
            tables.put(tier, new Table(new IntRange(rolls.getFirst(), rolls.getLast()), new WeightedPool<>(entries)));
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

    private static ArmorTrim trim(Map<?, ?> row, Material armor) {
        if (!(row.get("trim") instanceof Map<?, ?> trim)) return null;
        var registries = RegistryAccess.registryAccess();
        var material = registries.getRegistry(RegistryKey.TRIM_MATERIAL)
            .get(NamespacedKey.minecraft(Objects.toString(trim.get("material"), "")));
        var pattern = registries.getRegistry(RegistryKey.TRIM_PATTERN)
            .get(NamespacedKey.minecraft(Objects.toString(trim.get("pattern"), "")));
        if (material == null || pattern == null || !(ItemStack.of(armor).getItemMeta() instanceof ArmorMeta)) {
            throw new IllegalArgumentException("Invalid armor trim " + row);
        }
        return new ArmorTrim(material, pattern);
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
        var table = tables.get(tier);
        int count = table.rolls().sample(random);
        for (int i = 0; i < count; i++) {
            var entry = table.pool().draw(random);
            var stack = entry.item().roll(random);
            if (entry.trim() != null) stack.editMeta(ArmorMeta.class, meta -> meta.setTrim(entry.trim()));
            inventory.setItem(slots.get(index++), stack);
        }
    }
}
