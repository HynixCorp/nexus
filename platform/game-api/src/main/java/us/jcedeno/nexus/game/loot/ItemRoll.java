package us.jcedeno.nexus.game.loot;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import java.util.*;
import java.util.random.RandomGenerator;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;

/** Validated, rollable item definition shared by kit and chest configuration. */
public record ItemRoll(Material material, IntRange amount, Map<Enchantment, IntRange> enchants) {
    public ItemRoll {
        if (!material.isItem() || material.isAir() || amount.min() < 1 || amount.max() > material.getMaxStackSize())
            throw new IllegalArgumentException("Invalid stack for " + material);
        enchants = Map.copyOf(enchants);
    }

    public ItemStack roll(RandomGenerator random) {
        return roll(random, enchants.entrySet().stream());
    }

    /** Samples enchantments in registry key order for seed-stable rolls across servers. */
    public ItemStack rollOrdered(RandomGenerator random) {
        return roll(random, enchants.entrySet().stream()
            .sorted(Map.Entry.comparingByKey(Comparator.comparing(Enchantment::key))));
    }

    private ItemStack roll(RandomGenerator random, java.util.stream.Stream<Map.Entry<Enchantment, IntRange>> entries) {
        ItemStack stack = ItemStack.of(material, amount.sample(random));
        entries.forEach(entry -> {
            int level = entry.getValue().sample(random);
            if (level != 0) stack.addUnsafeEnchantment(entry.getKey(), level);
        });
        return stack;
    }

    public static ItemRoll read(ConfigurationSection node) {
        String key = node.getString("material", "");
        Material material = Material.matchMaterial(key);
        if (material == null || !material.isItem()) throw new IllegalArgumentException("Unknown item " + key);
        var levels = new HashMap<Enchantment, IntRange>();
        var enchants = node.getConfigurationSection("enchants");
        if (enchants != null) for (String id : enchants.getKeys(false)) {
            NamespacedKey name = NamespacedKey.fromString(id);
            Enchantment enchant = name == null ? null : RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT).get(name);
            if (enchant == null) throw new IllegalArgumentException("Unknown enchantment " + id);
            levels.put(enchant, IntRange.read(enchants, id, 1, 1, 255));
        }
        return new ItemRoll(material, IntRange.read(node, "amount", 1, 1, material.getMaxStackSize()), levels);
    }
}
