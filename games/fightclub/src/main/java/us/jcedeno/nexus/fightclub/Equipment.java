package us.jcedeno.nexus.fightclub;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.random.RandomGenerator;
import us.jcedeno.nexus.game.kit.Kit;
import us.jcedeno.nexus.game.kit.KitRegistry;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;

/** Validated starter armour, supplies and repeatable advancement bundles for a single kit. */
final class Equipment {
    private record Reward(int levels, List<ItemStack> items) {}
    private final Kit starter;
    private final List<Reward> rewards;

    Equipment(ConfigurationSection root, String id) {
        starter = new KitRegistry(root).get(id).orElseThrow(() -> new IllegalArgumentException("Unknown kit " + id));
        var kit = requireSection(root, id);
        var rounds = requireSection(kit, "rewards");
        var result = new ArrayList<Reward>();
        for (int i = 1; i <= rounds.getKeys(false).size(); i++) {
            var section = requireSection(rounds, Integer.toString(i));
            var items = new ArrayList<>(loadItems(section.getStringList("items")));
            for (String entry : section.getStringList("books")) {
                String[] parts = entry.split(" ");
                var key = Objects.requireNonNull(NamespacedKey.fromString(parts[0]));
                var enchant = Objects.requireNonNull(RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT).get(key), "Unknown enchant " + key);
                int level = Integer.parseInt(parts[1]);
                if (level < 1 || level > enchant.getMaxLevel()) throw new IllegalArgumentException(entry);
                var book = ItemStack.of(Material.ENCHANTED_BOOK);
                book.editMeta(EnchantmentStorageMeta.class, m -> m.addStoredEnchant(enchant, level, false));
                items.add(book);
            }
            int levels = section.getInt("levels");
            if (levels < 0 || levels > 100) throw new IllegalArgumentException("Invalid reward levels");
            result.add(new Reward(levels, List.copyOf(items)));
        }
        if (result.isEmpty()) throw new IllegalArgumentException("Missing kit reward tiers");
        rewards = List.copyOf(result);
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
