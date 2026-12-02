package us.jcedeno.nexus.kitpvp;

import com.destroystokyo.paper.event.entity.EntityKnockbackByEntityEvent;
import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.WindCharge;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.persistence.PersistentDataType;

final class KitPlayerEvents implements Listener {
    private final KitMatch match;

    KitPlayerEvents(KitMatch match) { this.match = match; }

    @EventHandler
    public void join(PlayerJoinEvent event) { match.join(event.getPlayer()); }

    @EventHandler
    public void quit(PlayerQuitEvent event) { match.quit(event.getPlayer()); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        var fighter = match.fighter(event.getPlayer());
        if (fighter == null || !event.hasChangedPosition()) return;
        if (!match.allowMove(fighter, event.getFrom(), event.getTo())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void moved(PlayerMoveEvent event) {
        var fighter = match.fighter(event.getPlayer());
        if (fighter != null && event.hasChangedPosition()) match.moved(fighter, event.getTo());
    }

    private static Player playerSource(Entity entity) {
        if (entity instanceof Player player) return player;
        return entity instanceof Projectile projectile && projectile.getShooter() instanceof Player player ? player : null;
    }

    private boolean validSource(Combat.Fighter attacker, Entity source) {
        if (!(source instanceof Projectile projectile)) return true;
        return attacker != null && attacker.life != null && attacker.life.toString().equals(
            projectile.getPersistentDataContainer().get(match.key("projectile_life"), PersistentDataType.STRING));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        var target = match.fighter(player);
        if (target == null) return;
        if (event.getCause() == EntityDamageEvent.DamageCause.KILL) return;
        Entity direct = event.getDamageSource().getDirectEntity();
        Player source = playerSource(event.getDamageSource().getCausingEntity());
        if (source == null) source = playerSource(direct);
        var attacker = source == null ? null : match.fighter(source);
        if (!match.inCombatArea(target) || !validSource(attacker, direct)
            || source != null && !source.equals(player) && !match.opponents(attacker, target)) {
            event.setCancelled(true);
        } else if (target.room.sumo() && source != null) {
            // Keep vanilla hit reactions and knockback without ending a sumo life by melee damage.
            event.setDamage(Math.min(event.getDamage(), 1));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void recordHit(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player) || event.getFinalDamage() <= 0) return;
        var victim = match.fighter(player);
        var attacker = playerSource(event.getDamageSource().getCausingEntity());
        if (attacker == null) attacker = playerSource(event.getDamageSource().getDirectEntity());
        if (attacker == null) return;
        var hitter = match.fighter(attacker);
        if (match.opponents(hitter, victim)) match.combat.hit(hitter, victim, match.ticks());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void knockback(EntityKnockbackByEntityEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        var victim = match.fighter(player);
        if (victim == null) return;
        var source = playerSource(event.getHitBy());
        var hitter = source == null ? null : match.fighter(source);
        if (!match.inCombatArea(victim) || !validSource(hitter, event.getHitBy())
            || source != null && !source.equals(player) && !match.opponents(hitter, victim)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void recordGust(EntityKnockbackByEntityEvent event) {
        if (!(event.getEntity() instanceof Player player) || !(event.getHitBy() instanceof WindCharge charge)
            || !(charge.getShooter() instanceof Player source) || event.getKnockback().lengthSquared() == 0) return;
        var victim = match.fighter(player);
        var hitter = match.fighter(source);
        if (match.opponents(hitter, victim)) match.combat.hit(hitter, victim, match.ticks());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void protectLaunch(ProjectileLaunchEvent event) {
        if (!(event.getEntity().getShooter() instanceof Player player)) return;
        var fighter = match.fighter(player);
        if (fighter != null && !match.inCombatArea(fighter)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void launch(ProjectileLaunchEvent event) {
        if (!(event.getEntity().getShooter() instanceof Player player)) return;
        var fighter = match.fighter(player);
        if (!match.inCombatArea(fighter)) return;
        event.getEntity().getPersistentDataContainer().set(match.key("projectile_life"), PersistentDataType.STRING,
            fighter.life.toString());
        us.jcedeno.nexus.core.NexusApi.get().cosmetics().projectile(player, event.getEntity());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void protectKit(PlayerDeathEvent event) {
        if (match.fighter(event.getPlayer()) == null) return;
        event.deathMessage(null);
        event.setKeepInventory(false);
        event.getDrops().clear();
        event.setDroppedExp(0);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        var fighter = match.fighter(event.getPlayer());
        if (fighter != null) match.death(fighter);
    }

    @EventHandler
    public void respawn(PlayerRespawnEvent event) {
        var fighter = match.fighter(event.getPlayer());
        if (fighter != null) event.setRespawnLocation(match.arena.spawn(fighter.room));
    }

    @EventHandler
    public void postRespawn(PlayerPostRespawnEvent event) {
        var fighter = match.fighter(event.getPlayer());
        if (fighter != null) match.equip(fighter);
    }

    @EventHandler(ignoreCancelled = true)
    public void drop(PlayerDropItemEvent event) {
        if (match.fighter(event.getPlayer()) != null) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && match.fighter(player) != null) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void consume(PlayerItemConsumeEvent event) {
        var fighter = match.fighter(event.getPlayer());
        if (fighter != null && !match.inCombatArea(fighter)) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void portal(PlayerPortalEvent event) {
        if (match.fighter(event.getPlayer()) != null) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) {
        if (event.getBlock().getWorld() == match.arena.world()) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        if (event.getBlock().getWorld() == match.arena.world()) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void entityExplosion(EntityExplodeEvent event) {
        if (event.getLocation().getWorld() == match.arena.world()) event.blockList().clear();
    }

    @EventHandler(ignoreCancelled = true)
    public void blockExplosion(BlockExplodeEvent event) {
        if (event.getBlock().getWorld() == match.arena.world()) event.blockList().clear();
    }
}
