package us.jcedeno.nexus.skywars;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import java.util.HashMap;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.game.loot.IntRange;
import us.jcedeno.nexus.game.loot.ItemRoll;

/** A validated YAML item definition shared by chest loot and kits. */
final class ItemSpec {
    private ItemSpec() {}
    static ItemRoll read(Map<?, ?> entry) {
        Material material = material(entry.get("item"));
        var amount = readRange(entry.containsKey("amount") ? entry.get("amount") : 1);
        if (amount.max() > material.getMaxStackSize()) {
            throw new IllegalArgumentException("Amount exceeds stack size for " + material);
        }
        var enchants = new HashMap<Enchantment, IntRange>();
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
        return new ItemRoll(material, amount, enchants);
    }

    static Material material(Object value) {
        Material material = value == null ? null : Material.matchMaterial(value.toString());
        if (material == null || !material.isItem() || material.isAir()) {
            throw new IllegalArgumentException("Invalid item " + value);
        }
        return material;
    }

    static IntRange readRange(Object value) {
        var range = IntRange.parse(value.toString());
        if (range.min() < 1) throw new IllegalArgumentException("Invalid positive range " + value);
        return range;
    }
}
