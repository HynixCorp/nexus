package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Item;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.inventory.ItemStack;

/** Natural leaves yield extra apples and gravel yields flint more often. */
final class VanillaPlus extends LeafDrops {
    VanillaPlus() {
        super("vanillaplus", "Vanilla+", Material.APPLE, "Natural leaves yield extra apples and gravel yields flint more often.", Material.APPLE, 0.03);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void gravel(BlockDropItemEvent event) {
        if (!playing(event.getPlayer()) || event.getBlockState().getType() != Material.GRAVEL
                || event.getPlayer().getInventory().getItemInMainHand().containsEnchantment(Enchantment.SILK_TOUCH)) return;
        for (Item item : event.getItems()) {
            if (item.getItemStack().getType() == Material.GRAVEL
                    && ThreadLocalRandom.current().nextDouble() < number("flint-chance", 0.3, 0, 1)) {
                item.setItemStack(new ItemStack(Material.FLINT, item.getItemStack().getAmount()));
            }
        }
    }
}
