package us.jcedeno.nexus.game.phase;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.PlayerDropItemEvent;

/** Lobby rules active only during waiting and countdown. */
final class LobbyProtection implements Listener {
    @EventHandler public void damage(EntityDamageEvent e) { if (e.getEntity() instanceof Player) e.setCancelled(true); }
    @EventHandler public void hunger(FoodLevelChangeEvent e) { e.setCancelled(true); }
    @EventHandler public void build(BlockPlaceEvent e) { e.setCancelled(true); }
    @EventHandler public void breakBlock(BlockBreakEvent e) { e.setCancelled(true); }
    @EventHandler public void drop(PlayerDropItemEvent e) { e.setCancelled(true); }
}
