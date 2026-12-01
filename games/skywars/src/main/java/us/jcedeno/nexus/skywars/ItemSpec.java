package us.jcedeno.nexus.skywars;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import java.util.HashMap;
import java.util.Map;
import java.util.random.RandomGenerator;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.skywars.LootRoller.Range;

/** A validated YAML item definition shared by chest loot and kits. */
record ItemSpec(Material material, Range amount, Map<Enchantment, Range> enchants) {
    static ItemSpec read(Map<?, ?> entry) {
        Material material = material(entry.get("item"));
        var amount = readRange(entry.containsKey("amount") ? entry.get("amount") : 1);
        if (amount.max() > material.getMaxStackSize()) {
            throw new IllegalArgumentException("Amount exceeds stack size for " + material);
        }
        var enchants = new HashMap<Enchantment, Range>();
        if (entry.get("enchants") instanceof Map<?, ?> configured) {
            var registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT);
            configured.forEach((key, value) -> {
                NamespacedKey name = NamespacedKey.fromString(key.toString());
                Enchantment enchant = name == null ? null : registry.get(name);
                var range = readRange(value);
                if (enchant == null || range.max() > enchant.getMaxLevel()
                    || !enchant.canEnchantItem(ItemStack.of(material))) {
                    throw new IllegalArgumentException("Invalid enchantment " + key + " for " + material);
                }
                enchants.put(enchant, range);
            });
        }
        return new ItemSpec(material, amount, Map.copyOf(enchants));
    }

    static Material material(Object value) {
        Material material = value == null ? null : Material.matchMaterial(value.toString());
        if (material == null || !material.isItem() || material.isAir()) {
            throw new IllegalArgumentException("Invalid item " + value);
        }
        return material;
    }

    static Range readRange(Object value) {
        String[] parts = value.toString().split("\\.\\.", -1);
        return switch (parts.length) {
            case 1 -> new Range(Integer.parseInt(parts[0]), Integer.parseInt(parts[0]));
            case 2 -> new Range(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
            default -> throw new IllegalArgumentException("Invalid range " + value);
        };
    }

    ItemStack roll(RandomGenerator random) {
        var item = ItemStack.of(material, amount.roll(random));
        // Registry object hashes can vary between server runs. Sort before consuming random values.
        enchants.entrySet().stream().sorted(Map.Entry.comparingByKey(
            java.util.Comparator.comparing(Enchantment::key))).forEach(entry ->
                item.addUnsafeEnchantment(entry.getKey(), entry.getValue().roll(random)));
        return item;
    }
}
