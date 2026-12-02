package us.jcedeno.nexus.arcade;

import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.EquipmentSlot;

/** Routes Paper input into the current microgame and keeps the disposable arenas protected. */
final class ArcadeEvents implements Listener {
    private final ArcadeMatch match;

    ArcadeEvents(ArcadeMatch match) {
        this.match = match;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) {
        match.join(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        match.quit(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        var game = match.playing();
        Player player = event.getPlayer();
        if (game != null && game.playing(player) && event.getTo() != null) {
            if (event.hasChangedPosition() || event.hasChangedOrientation()) {
                match.activity(player);
            }
            game.move(event);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void interact(PlayerInteractEvent event) {
        event.setCancelled(true);
        var game = match.playing();
        if (event.getHand() == EquipmentSlot.HAND && game != null && game.playing(event.getPlayer())) {
            match.activity(event.getPlayer());
            game.use(event.getPlayer(), event);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void interactEntity(PlayerInteractEntityEvent event) {
        event.setCancelled(true);
        var game = match.playing();
        if (event.getHand() == EquipmentSlot.HAND && game != null && game.playing(event.getPlayer())) {
            match.activity(event.getPlayer());
            game.useOnEntity(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player victim)) {
            return;
        }
        event.setCancelled(true);
        var game = match.playing();
        if (game != null && game.playing(victim) && event instanceof EntityDamageByEntityEvent damage
            && damage.getDamager() instanceof Player attacker && game.playing(attacker) && !attacker.equals(victim)) {
            match.activity(attacker);
            game.hit(attacker, victim);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void launch(ProjectileLaunchEvent event) {
        var game = match.playing();
        if (game != null && event.getEntity().getShooter() instanceof Player shooter && game.playing(shooter)) {
            match.arena.track(event.getEntity());
            match.api.cosmetics().projectile(shooter, event.getEntity());
            match.activity(shooter);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void projectile(ProjectileHitEvent event) {
        var game = match.playing();
        Projectile projectile = event.getEntity();
        if (projectile.getWorld() != match.arena.world()) {
            return;
        }
        event.setCancelled(true);
        if (game != null) {
            game.projectile(projectile, event.getHitEntity() instanceof Player victim ? victim : null);
        }
        match.arena.remove(projectile);
    }

    @EventHandler public void hunger(FoodLevelChangeEvent event) { event.setCancelled(true); }
    @EventHandler public void drop(PlayerDropItemEvent event) { event.setCancelled(true); }
    @EventHandler public void pickup(EntityPickupItemEvent event) { event.setCancelled(true); }
    @EventHandler public void swap(PlayerSwapHandItemsEvent event) { event.setCancelled(true); }
    @EventHandler public void place(BlockPlaceEvent event) { event.setCancelled(true); }
    @EventHandler public void breakBlock(BlockBreakEvent event) { event.setCancelled(true); }
    @EventHandler public void click(InventoryClickEvent event) { event.setCancelled(true); }
    @EventHandler public void drag(InventoryDragEvent event) { event.setCancelled(true); }
    @EventHandler public void open(InventoryOpenEvent event) { event.setCancelled(true); }
}
