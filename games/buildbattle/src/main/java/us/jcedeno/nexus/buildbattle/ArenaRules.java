package us.jcedeno.nexus.buildbattle;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.hanging.HangingPlaceEvent;
import org.bukkit.event.player.*;
import org.bukkit.event.vehicle.VehicleCreateEvent;
import org.bukkit.event.world.PortalCreateEvent;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;

/** Restricts arena movement and stops vanilla side effects that bypass direct placement checks. */
final class ArenaRules implements Listener {
    private final BuildMatch match;

    ArenaRules(BuildMatch match) { this.match = match; }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    void move(PlayerMoveEvent event) {
        if (event instanceof PlayerTeleportEvent || !event.hasChangedPosition()) return;
        if (!match.mayMove(event.getPlayer(), event.getTo())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    void teleport(PlayerTeleportEvent event) {
        if (!match.mayTeleport(event.getPlayer(), event.getFrom(), event.getTo())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH)
    @SuppressWarnings("deprecation") // Paper currently exposes the vanilla interaction flag through BlockType.
    void interact(PlayerInteractEvent event) {
        if (!event.getAction().isRightClick()) {
            if (event.getAction() == Action.PHYSICAL) event.setCancelled(true);
            return;
        }
        var player = event.getPlayer();
        if (event.getHand() == EquipmentSlot.HAND && match.useHotbar(player)) {
            event.setCancelled(true);
            return;
        }
        var plot = match.editable(player);
        var block = event.getClickedBlock();
        var item = event.getItem();
        // Paper skips the native placement path when useInteractedBlock is denied.
        // On usable blocks, sneak to place the held block without activating the target.
        if (plot == null || item == null || block == null || !PlotProtection.safeItem(item.getType())
            || !plot.bounds.inside(block.getX(), block.getZ())
            || block.getType().asBlockType().isInteractable() && !player.isSneaking()) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    void join(PlayerJoinEvent event) { match.sync(event.getPlayer()); }

    @EventHandler void drop(PlayerDropItemEvent event) { event.setCancelled(true); }
    @EventHandler void entityUse(PlayerInteractEntityEvent event) { event.setCancelled(true); }
    @EventHandler void atEntity(PlayerInteractAtEntityEvent event) { event.setCancelled(true); }
    @EventHandler void hurt(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player || match.owns(event.getEntity().getWorld())) event.setCancelled(true);
    }
    @EventHandler void hunger(FoodLevelChangeEvent event) { event.setCancelled(true); }
    @EventHandler void portal(PlayerPortalEvent event) { event.setCancelled(true); }
    @EventHandler void eat(PlayerItemConsumeEvent event) { event.setCancelled(true); }
    @EventHandler void fish(PlayerFishEvent event) { event.setCancelled(true); }
    @EventHandler void armor(PlayerArmorStandManipulateEvent event) { event.setCancelled(true); }
    @EventHandler void sign(SignChangeEvent event) {
        var plot = match.editable(event.getPlayer());
        if (plot == null || !plot.allows(event.getBlock(), event.getPlayer().getWorld()) || match.guessMode()) {
            event.setCancelled(true);
        }
    }

    @EventHandler void spawn(EntitySpawnEvent event) {
        if (!PlotProtection.ambientEntityAllowed(event.getEntity())) block(event.getLocation(), event);
    }
    @EventHandler void mob(CreatureSpawnEvent event) { block(event.getLocation(), event); }
    @EventHandler void vehicle(VehicleCreateEvent event) { block(event.getVehicle().getLocation(), event); }
    @EventHandler void projectile(ProjectileLaunchEvent event) { block(event.getEntity().getLocation(), event); }
    @EventHandler void entityPlace(EntityPlaceEvent event) { block(event.getEntity().getLocation(), event); }
    @EventHandler void hanging(HangingPlaceEvent event) { block(event.getEntity().getLocation(), event); }
    @EventHandler void entityBlocks(EntityChangeBlockEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void explosion(EntityExplodeEvent event) { block(event.getLocation(), event); }
    @EventHandler void blockExplosion(BlockExplodeEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void portalBlocks(PortalCreateEvent event) { block(event.getWorld(), event); }
    @EventHandler void physics(BlockPhysicsEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void pistonExtend(BlockPistonExtendEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void pistonRetract(BlockPistonRetractEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void dispense(BlockDispenseEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void flow(BlockFromToEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void fluid(FluidLevelChangeEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void soak(SpongeAbsorbEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void ignite(BlockIgniteEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void prime(TNTPrimeEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void burn(BlockBurnEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void spread(BlockSpreadEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void form(BlockFormEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void fade(BlockFadeEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void grow(BlockGrowEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void fertilize(BlockFertilizeEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void leaves(LeavesDecayEvent event) { block(event.getBlock().getWorld(), event); }
    @EventHandler void tree(org.bukkit.event.world.StructureGrowEvent event) { block(event.getWorld(), event); }
    @EventHandler void signal(BlockRedstoneEvent event) {
        if (match.owns(event.getBlock().getWorld())) event.setNewCurrent(0);
    }

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    void guess(io.papermc.paper.event.player.AsyncChatEvent event) {
        match.guessChat(event);
    }

    private void block(Location at, Cancellable event) { block(at.getWorld(), event); }
    private void block(World world, Cancellable event) {
        if (match.owns(world)) event.setCancelled(true);
    }
}
