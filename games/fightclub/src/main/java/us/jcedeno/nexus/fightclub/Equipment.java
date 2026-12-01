package us.jcedeno.nexus.fightclub;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.random.RandomGenerator;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.potion.PotionType;
import us.jcedeno.nexus.game.kit.Kit;
import us.jcedeno.nexus.game.kit.KitRegistry;

/** Validated starter armour, supplies and repeatable advancement bundles for a single kit. */
final class Equipment {
    private record Reward(int levels, List<ItemStack> items) {}
    private final Kit starter;
    private final List<ItemStack> finalPotions;
    private final List<Reward> rewards;

    Equipment(ConfigurationSection root, String id) {
        starter = new KitRegistry(root).get(id).orElseThrow(() -> new IllegalArgumentException("Unknown kit " + id));
        var kit = requireSection(root, id);
        finalPotions = potions(kit, "final-potions", Material.POTION);
        var rounds = requireSection(kit, "rewards");
        var result = new ArrayList<Reward>();
        for (int i = 1; i <= rounds.getKeys(false).size(); i++) {
            var section = requireSection(rounds, Integer.toString(i));
            var items = new ArrayList<>(loadItems(section.getStringList("items")));
            items.addAll(potions(section, "splash-potions", Material.SPLASH_POTION));
            section.getStringList("books").forEach(entry -> items.add(book(entry)));
            int levels = section.getInt("levels");
            if (levels < 0 || levels > 100) throw new IllegalArgumentException("Invalid reward levels");
            result.add(new Reward(levels, List.copyOf(items)));
        }
        if (result.isEmpty()) throw new IllegalArgumentException("Missing kit reward tiers");
        rewards = List.copyOf(result);
    }

    private static ItemStack book(String entry) {
        String[] parts = entry.trim().split("\\s+");
        if (parts.length != 2) throw new IllegalArgumentException("Expected enchantment and level: " + entry);
        var key = Objects.requireNonNull(NamespacedKey.fromString(parts[0]), "Invalid enchantment " + entry);
        var registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT);
        var enchant = Objects.requireNonNull(registry.get(key), "Unknown enchantment " + key);
        int level = Integer.parseInt(parts[1]);
        if (level < 1 || level > enchant.getMaxLevel()) throw new IllegalArgumentException("Invalid book level " + entry);
        var book = ItemStack.of(Material.ENCHANTED_BOOK);
        book.editMeta(EnchantmentStorageMeta.class, meta -> meta.addStoredEnchant(enchant, level, false));
        return book;
    }

    private static List<ItemStack> potions(ConfigurationSection section, String key, Material material) {
        var items = new ArrayList<ItemStack>();
        for (String name : section.getStringList(key)) {
            var type = PotionType.valueOf(name.toUpperCase(java.util.Locale.ROOT));
            var stack = ItemStack.of(material);
            stack.editMeta(PotionMeta.class, meta -> meta.setBasePotionType(type));
            items.add(stack);
        }
        return List.copyOf(items);
    }

    void equipFinalist(Player player) {
        finalPotions.forEach(item -> player.getInventory().addItem(item.clone()));
    }

    private static ConfigurationSection requireSection(ConfigurationSection section, String path) {
        return Objects.requireNonNull(section.getConfigurationSection(path), "Missing kit section " + path);
    }

    private static List<ItemStack> loadItems(List<String> entries) {
        var result = new ArrayList<ItemStack>();
        for (String entry : entries) {
            String[] parts = entry.trim().split("\\s+");
            Material type = Objects.requireNonNull(Material.matchMaterial(parts[0]), "Unknown kit material " + entry);
            int amount = parts.length == 2 ? Integer.parseInt(parts[1]) : 1;
            if (parts.length > 2 || !type.isItem() || type.isAir() || amount < 1 || amount > type.getMaxStackSize())
                throw new IllegalArgumentException("Invalid kit stack " + entry);
            result.add(ItemStack.of(type, amount));
        }
        return List.copyOf(result);
    }

    void start(Player player) {
        var inventory = player.getInventory();
        inventory.clear();
        starter.apply(player, RandomGenerator.getDefault());
        player.setLevel(0);
        player.setExp(0);
        inventory.setHeldItemSlot(0);
    }

    void reward(Player player, int round) {
        var reward = rewards.get(Math.min(round, rewards.size()) - 1);
        player.giveExpLevels(reward.levels());
        reward.items().forEach(item -> player.getInventory().addItem(item.clone()));
    }
}
