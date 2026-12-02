package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.ItemStack;

/** Contenders craft through redstone-powered crafters with a starter crafter and button. */
final class CraftersBan extends StarterGear {
    CraftersBan() {
        super("craftersban", "Crafter's Ban", Material.CRAFTER, "Craft with crafters. Personal grids and crafting tables are disabled.");
    }

    @Override public boolean lobbyOnly() { return true; }

    @Override void equip(Player player) {
        give(player, ItemStack.of(Material.CRAFTER, integer("starter-crafters", 1, 1, 8)));
        give(player, ItemStack.of(Material.STONE_BUTTON, integer("starter-buttons", 2, 1, 8)));
    }

    @EventHandler(ignoreCancelled = true)
    public void craft(CraftItemEvent event) {
        if (event.getWhoClicked() instanceof Player player && playing(player)) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        if (playing(event.getPlayer()) && event.getBlockPlaced().getType() == Material.CRAFTING_TABLE) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void interact(PlayerInteractEvent event) {
        if (event.getAction().isRightClick() && playing(event.getPlayer()) && event.getClickedBlock() != null
                && event.getClickedBlock().getType() == Material.CRAFTING_TABLE) {
            event.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY);
        }
    }
}
