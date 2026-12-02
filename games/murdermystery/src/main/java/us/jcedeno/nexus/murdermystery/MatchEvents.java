package us.jcedeno.nexus.murdermystery;

import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.EquipmentSlot;

/** Paper input and protection listeners for the isolated game server. */
final class MatchEvents implements Listener {
    private final MurderMysteryMatch match;

    MatchEvents(MurderMysteryMatch match) {
        this.match = match;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) {
        match.join(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOW)
    public void quit(PlayerQuitEvent event) {
        match.quit(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void damage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player victim)) {
            return;
        }
        boolean allowed = !event.isCancelled();
        event.setCancelled(true);
        if (allowed && event instanceof EntityDamageByEntityEvent hit
            && hit.getDamager() instanceof Player attacker
            && event.getCause() == EntityDamageEvent.DamageCause.ENTITY_ATTACK) {
            match.combat.melee(attacker, victim, attacker.getInventory().getItemInMainHand());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void shoot(EntityShootBowEvent event) {
        if (event.getEntity() instanceof Player player) {
            match.combat.shoot(player, event);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void projectileHit(ProjectileHitEvent event) {
        match.combat.arrowHit(event);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void interact(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND || !event.getAction().isRightClick()) {
            return;
        }
        if (event.getClickedBlock() != null && event.getClickedBlock().getType() == Material.SPRUCE_DOOR
            && match.canFight(event.getPlayer())) {
            match.activity(event.getPlayer());
            return;
        }
        if (match.combat.tool(event.getPlayer(), event.getItem())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        if (event.hasChangedPosition() || event.hasChangedOrientation()) {
            match.activity(event.getPlayer());
        }
    }

    @EventHandler
    public void death(PlayerDeathEvent event) {
        event.getDrops().clear();
        event.setDroppedExp(0);
        event.deathMessage(null);
        match.environment(event.getPlayer());
    }

    @EventHandler
    public void respawn(PlayerRespawnEvent event) {
        event.setRespawnLocation(match.respawn(event.getPlayer()));
    }

    @EventHandler public void hunger(FoodLevelChangeEvent event) { event.setCancelled(true); }
    @EventHandler public void place(BlockPlaceEvent event) { event.setCancelled(true); }
    @EventHandler public void breakBlock(BlockBreakEvent event) { event.setCancelled(true); }
    @EventHandler public void drop(PlayerDropItemEvent event) { event.setCancelled(true); }
    @EventHandler public void swap(PlayerSwapHandItemsEvent event) { event.setCancelled(true); }
    @EventHandler public void click(InventoryClickEvent event) {
        if (event.getClickedInventory() instanceof org.bukkit.inventory.PlayerInventory) {
            event.setCancelled(true);
        }
    }

    @EventHandler public void drag(InventoryDragEvent event) { event.setCancelled(true); }

    @EventHandler
    public void pickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player) {
            event.setCancelled(true);
        }
    }
}
