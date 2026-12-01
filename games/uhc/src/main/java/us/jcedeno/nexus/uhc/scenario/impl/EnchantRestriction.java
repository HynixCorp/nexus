package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.enchantment.EnchantItemEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.inventory.ItemStack;

/** Prevents table enchanting and applying enchanted books at anvils. */
abstract class EnchantRestriction extends Rule {
    EnchantRestriction(String id, String name, Material icon, String summary, String... conflicts) {
        super(id, name, icon, summary, conflicts);
    }
    @EventHandler(ignoreCancelled = true)
    public void enchant(EnchantItemEvent event) {
        if (playing(event.getEnchanter())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void open(InventoryOpenEvent event) {
        if (event.getPlayer() instanceof Player player && playing(player)
                && event.getInventory().getType() == InventoryType.ENCHANTING) event.setCancelled(true);
    }

    @EventHandler
    public void anvil(PrepareAnvilEvent event) {
        if (event.getView().getPlayer() instanceof Player player && playing(player) && flag("block-anvil-enchants", true)) {
            ItemStack addition = event.getInventory().getItem(1);
            if (addition != null && (addition.getType() == Material.ENCHANTED_BOOK || !addition.getEnchantments().isEmpty())) {
                event.setResult(null);
            }
        }
    }
}
