package us.jcedeno.nexus.bridge;

import com.destroystokyo.paper.event.entity.EntityKnockbackByEntityEvent;
import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import java.util.HashSet;
import java.util.Set;
import org.bukkit.Material;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.WindCharge;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Event.Result;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerPickupArrowEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.ItemStack;

final class BridgeEvents implements Listener {
    private final BridgeMatch match;
    private final Set<Projectile> projectiles = new HashSet<>();

    BridgeEvents(BridgeMatch match) {
        this.match = match;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) {
        match.entered(event.getPlayer());
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        match.left(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        if (event.hasChangedPosition()) match.moved(event.getPlayer(), event.getTo());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player victim) || !match.arena().world().equals(victim.getWorld())) return;
        var attacker = playerSource(event.getDamageSource().getCausingEntity());
        if (!match.active(victim) || (attacker != null && !attacker.equals(victim) && !opponents(attacker, victim))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void knockback(EntityKnockbackByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim) || !match.arena().world().equals(victim.getWorld())) return;
        var attacker = playerSource(event.getHitBy());
        if (!match.active(victim) || (attacker != null && !attacker.equals(victim) && !opponents(attacker, victim))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void windKnockback(EntityKnockbackByEntityEvent event) {
        if (!(event.getHitBy() instanceof WindCharge charge) || !(event.getEntity() instanceof Player victim)
                || !(charge.getShooter() instanceof Player attacker) || !opponents(attacker, victim)
                || event.getKnockback().lengthSquared() == 0) return;
        match.creditKnockback(attacker, victim);
    }

    private boolean opponents(Player attacker, Player victim) {
        return match.active(attacker) && match.active(victim) && match.side(attacker) != match.side(victim);
    }

    private static Player playerSource(Entity entity) {
        if (entity instanceof Player player) return player;
        return entity instanceof Projectile projectile && projectile.getShooter() instanceof Player player ? player : null;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void protectKit(PlayerDeathEvent event) {
        if (!match.active(event.getPlayer())) return;
        event.deathMessage(null);
        event.setKeepInventory(true);
        event.getDrops().clear();
        event.setDroppedExp(0);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        var player = event.getPlayer();
        if (!match.active(player)) return;
        match.recordDeath(player, player.getLocation());
    }

    @EventHandler
    public void respawn(PlayerRespawnEvent event) {
        if (match.side(event.getPlayer()) == null) return;
        event.setRespawnLocation(match.complete() ? match.arena().spectator() : match.spawnPoint(event.getPlayer()));
    }

    @EventHandler
    public void postRespawn(PlayerPostRespawnEvent event) {
        if (match.side(event.getPlayer()) == null) return;
        if (match.complete()) event.getPlayer().setGameMode(org.bukkit.GameMode.SPECTATOR);
        else match.equip(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        var player = event.getPlayer();
        var arena = match.arena();
        if (!arena.world().equals(event.getBlockPlaced().getWorld())) return;
        if (!match.active(player) || event instanceof BlockMultiPlaceEvent
                || event.getBlockPlaced().getType() != match.side(player).blocks || !arena.canBuild(event.getBlockPlaced())
                || !event.getBlockReplacedState().getType().isAir() || !event.canBuild()) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void interact(PlayerInteractEvent event) {
        var player = event.getPlayer();
        if (match.arena().world().equals(player.getWorld()) && !match.active(player)) {
            event.setUseItemInHand(Result.DENY);
            event.setUseInteractedBlock(Result.DENY);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void rememberBlock(BlockPlaceEvent event) {
        if (match.arena().world().equals(event.getBlockPlaced().getWorld())) {
            match.arena().placed(event.getBlockPlaced(), event.getBlockReplacedState().getBlockData());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) {
        if (!match.arena().world().equals(event.getBlock().getWorld())) return;
        if (!match.active(event.getPlayer()) || !match.arena().placedByPlayer(event.getBlock())) event.setCancelled(true);
        else event.setDropItems(false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void forgetBlock(BlockBreakEvent event) {
        if (match.arena().world().equals(event.getBlock().getWorld())) match.arena().broken(event.getBlock());
    }

    @EventHandler
    public void flow(BlockFromToEvent event) {
        if (match.arena().world().equals(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler
    public void explosion(EntityExplodeEvent event) {
        if (match.arena().world().equals(event.getLocation().getWorld())) event.blockList().clear();
    }

    @EventHandler
    public void blockExplosion(BlockExplodeEvent event) {
        if (match.arena().world().equals(event.getBlock().getWorld())) event.blockList().clear();
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void launch(ProjectileLaunchEvent event) {
        var projectile = event.getEntity();
        if (match.arena().world().equals(projectile.getWorld()) && projectile.getShooter() instanceof Player shooter
                && !match.active(shooter)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void trail(ProjectileLaunchEvent event) {
        var projectile = event.getEntity();
        if (projectile.getShooter() instanceof Player shooter && match.active(shooter)) {
            projectiles.add(projectile);
            match.api().cosmetics().projectile(shooter, projectile);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void bow(EntityShootBowEvent event) {
        if (event.getEntity() instanceof Player player && match.active(player) && arrow(event.getConsumable())) {
            match.arrowFired(player);
        }
    }

    private static boolean arrow(ItemStack consumable) {
        return consumable != null && consumable.getType() == Material.ARROW;
    }

    @EventHandler
    public void hunger(FoodLevelChangeEvent event) {
        if (match.arena().world().equals(event.getEntity().getWorld())) event.setCancelled(true);
    }

    @EventHandler
    public void drop(PlayerDropItemEvent event) {
        if (match.arena().world().equals(event.getPlayer().getWorld())) event.setCancelled(true);
    }

    @EventHandler
    public void pickup(EntityPickupItemEvent event) {
        if (match.arena().world().equals(event.getEntity().getWorld())) event.setCancelled(true);
    }

    @EventHandler
    public void pickupArrow(PlayerPickupArrowEvent event) {
        if (match.arena().world().equals(event.getPlayer().getWorld())) event.setCancelled(true);
    }

    void pruneProjectiles() {
        projectiles.removeIf(projectile -> !projectile.isValid());
    }

    void clearProjectiles() {
        projectiles.forEach(Entity::remove);
        projectiles.clear();
    }
}
