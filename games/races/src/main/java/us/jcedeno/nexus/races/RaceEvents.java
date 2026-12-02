package us.jcedeno.nexus.races;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInputEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.vehicle.VehicleEntityCollisionEvent;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.inventory.EquipmentSlot;
import us.jcedeno.nexus.races.RaceCourse.Tile;

final class RaceEvents implements Listener {
    private final RaceMatch match;

    RaceEvents(RaceMatch match) { this.match = match; }

    @EventHandler(priority = EventPriority.HIGH)
    public void join(PlayerJoinEvent event) { match.join(event.getPlayer()); }

    @EventHandler
    public void quit(PlayerQuitEvent event) { match.quit(event.getPlayer()); }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        if (event.hasChangedPosition()) match.moved(event.getPlayer(), event.getTo());
    }

    @EventHandler
    public void input(PlayerInputEvent event) { match.input(event.getPlayer()); }

    @EventHandler
    public void vehicle(VehicleMoveEvent event) {
        if (event.getVehicle() instanceof Boat boat) match.boatMoved(boat, event.getTo());
    }

    @EventHandler(ignoreCancelled = true)
    public void collision(VehicleEntityCollisionEvent event) {
        if (event.getVehicle() instanceof Boat boat && match.controls(boat)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void interact(PlayerInteractEvent event) {
        if (!match.owns(event.getPlayer().getWorld()) || event.getHand() != EquipmentSlot.HAND) return;
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        event.setCancelled(true);
        var block = event.getClickedBlock();
        if (block != null && block.getType() == org.bukkit.Material.STONE_BUTTON) {
            match.trap(event.getPlayer(), new Tile(block.getX(), block.getY(), block.getZ()));
        } else {
            match.useItem(event.getPlayer());
        }
    }

    @EventHandler
    public void arrow(ProjectileHitEvent event) {
        if (event.getEntity() instanceof Arrow arrow && match.owns(arrow.getWorld())) {
            match.arrowHit(arrow, event.getHitEntity() instanceof Player player ? player : null);
        }
    }

    @EventHandler
    public void damage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player player && match.owns(player.getWorld())) event.setCancelled(true);
    }

    @EventHandler
    public void hunger(FoodLevelChangeEvent event) {
        if (match.owns(event.getEntity().getWorld())) event.setCancelled(true);
    }

    @EventHandler
    public void flow(BlockFromToEvent event) {
        if (match.owns(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler
    public void drop(PlayerDropItemEvent event) {
        if (match.owns(event.getPlayer().getWorld())) event.setCancelled(true);
    }

    @EventHandler
    public void inventory(InventoryClickEvent event) {
        if (event.getWhoClicked().getGameMode() != org.bukkit.GameMode.SPECTATOR
            && match.owns(event.getWhoClicked().getWorld())) event.setCancelled(true);
    }
}
