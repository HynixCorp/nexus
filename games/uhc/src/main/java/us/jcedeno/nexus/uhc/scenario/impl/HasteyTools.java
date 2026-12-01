package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.inventory.ItemStack;

/** Applies configured tool enchantments to a fresh crafting preview, including shift crafting. */
abstract class HasteyTools extends Rule {
    private final int level;
    HasteyTools(String id, String name, Material icon, String summary, int level, String... conflicts) {
        super(id, name, icon, summary, conflicts);
        this.level = level;
    }

    @EventHandler
    public void craft(PrepareItemCraftEvent event) {
        if (!(event.getView().getPlayer() instanceof Player player) || !playing(player)) return;
        ItemStack result = event.getInventory().getResult();
        if (result == null || !Enchantment.EFFICIENCY.canEnchantItem(result)) return;
        ItemStack tools = result.clone();
        tools.addUnsafeEnchantment(Enchantment.EFFICIENCY, Math.max(tools.getEnchantmentLevel(Enchantment.EFFICIENCY),
                integer("efficiency", level, 1, 5)));
        tools.addUnsafeEnchantment(Enchantment.UNBREAKING, Math.max(tools.getEnchantmentLevel(Enchantment.UNBREAKING),
                integer("unbreaking", level, 1, 3)));
        event.getInventory().setResult(tools);
    }
}
