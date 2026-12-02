package us.jcedeno.nexus.uhc.scenario.impl;

import com.destroystokyo.paper.event.player.PlayerLaunchProjectileEvent;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.inventory.ItemStack;

/** Converts each ender pearl into a wind charge for UHC contenders. */
final class WindWalker extends Rule {
    WindWalker() {
        super("windwalker", "Wind Walker", Material.WIND_CHARGE, "Wind charges replace ender pearls.");
    }

    @Override void start() { repeat(20L, () -> online(this::convertInventory)); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && playing(player)
                && event.getItem().getItemStack().getType() == Material.ENDER_PEARL) {
            event.getItem().setItemStack(convert(event.getItem().getItemStack()));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void launch(PlayerLaunchProjectileEvent event) {
        if (!playing(event.getPlayer()) || event.getItemStack().getType() != Material.ENDER_PEARL) return;
        event.setCancelled(true);
        later(1L, () -> {
            if (playing(event.getPlayer())) convertInventory(event.getPlayer());
        });
    }

    private void convertInventory(Player player) {
        var inventory = player.getInventory();
        var contents = inventory.getContents();
        for (int slot = 0; slot < contents.length; slot++) {
            var item = contents[slot];
            if (item != null && item.getType() == Material.ENDER_PEARL) inventory.setItem(slot, convert(item));
        }
    }

    private static ItemStack convert(ItemStack pearls) {
        return ItemStack.of(Material.WIND_CHARGE, pearls.getAmount());
    }
}
