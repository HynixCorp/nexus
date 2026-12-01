package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.ItemStack;

/** Right-click stew to heal immediately and receive the empty bowl. */
final class Soup extends Rule {
    Soup() {
        super("soup", "Soup", Material.MUSHROOM_STEW, "Right-click stew to heal immediately and receive the empty bowl.");
    }

    @EventHandler
    public void drink(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (!playing(player) || !event.getAction().isRightClick() || event.getHand() == null
                || event.useItemInHand() == Event.Result.DENY || player.getHealth() >= player.getAttribute(Attribute.MAX_HEALTH).getValue()) return;
        Material type = event.getMaterial();
        if (type != Material.MUSHROOM_STEW && type != Material.RABBIT_STEW) return;
        event.setCancelled(true);
        player.getInventory().setItem(event.getHand(), new ItemStack(Material.BOWL));
        player.heal(type == Material.MUSHROOM_STEW ? number("mushroom-heal", 4, 1, 20) : number("rabbit-heal", 8, 1, 20));
    }
}
