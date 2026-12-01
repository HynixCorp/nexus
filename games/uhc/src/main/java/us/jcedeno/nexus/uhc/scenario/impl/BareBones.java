package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.Set;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.inventory.ItemStack;

/** Gold and diamond mining and enchanting are disabled. Deaths yield a golden head and supplies. */
final class BareBones extends EnchantRestriction {
    BareBones() {
        super("barebones", "BareBones", Material.BONE, "Gold and diamond mining and enchanting are disabled. Deaths yield a golden head and supplies.", "goldless", "diamondless", "bloodgold", "blooddiamonds", "enchantless", "infiniteenchanter", "goldenretriever", "bleedingsweets");
    }

    @EventHandler(ignoreCancelled = true)
    public void mine(BlockBreakEvent event) {
        Material type = event.getBlock().getType();
        if (playing(event.getPlayer()) && (Tag.GOLD_ORES.isTagged(type) || Tag.DIAMOND_ORES.isTagged(type))) {
            event.setDropItems(false);
            event.setExpToDrop(0);
        }
    }

    @EventHandler
    public void craft(PrepareItemCraftEvent event) {
        if (!(event.getView().getPlayer() instanceof Player player) || !playing(player)) return;
        ItemStack result = event.getInventory().getResult();
        if (result != null && Set.of(Material.ENCHANTING_TABLE, Material.ANVIL, Material.GOLDEN_APPLE).contains(result.getType())) {
            event.getInventory().setResult(null);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        if (!playing(event.getEntity())) return;
        DeathLoot.head(this, event);
        DeathLoot.add(this, event, Material.DIAMOND, "diamonds", 1);
        DeathLoot.add(this, event, Material.STRING, "string", 2);
        DeathLoot.add(this, event, Material.ARROW, "arrows", 16);
    }
}
