package us.jcedeno.nexus.woolbattle;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import java.util.HashSet;
import java.util.Set;
import org.bukkit.Material;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Entity;
import org.bukkit.entity.FishHook;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.WindCharge;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityKnockbackByEntityEvent;
import org.bukkit.event.entity.EntityKnockbackEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerPickupArrowEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;

final class Events implements Listener {
    private final Match match;
    private final Set<Projectile> projectiles = new HashSet<>();

    Events(Match match) { this.match = match; }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) { match.joined(event.getPlayer()); }

    @EventHandler
    public void quit(PlayerQuitEvent event) { match.departed(event.getPlayer()); }

    @EventHandler
    public void eliminated(ParticipantEliminatedEvent event) { match.eliminated(event); }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player victim) || !match.arena.contains(victim.getWorld())) return;
        event.setCancelled(true);
        if (!(event instanceof EntityDamageByEntityEvent hit)) return;
        var source = hit.getDamager();
        var attacker = shooter(source);
        if (attacker == null || !match.opponents(attacker, victim)) return;
        if (source == attacker && attacker.getInventory().getItemInMainHand().getType() == Material.STICK) {
            var life = match.life(attacker);
            if (match.tick() < life.stickReady) return;
            var direction = victim.getLocation().toVector().subtract(attacker.getLocation().toVector());
            if (push(attacker, victim, direction, match.rules.stickStrength())) {
                life.stickReady = match.tick() + match.rules.stickTicks();
            }
        } else if (source instanceof AbstractArrow arrow) {
            push(attacker, victim, arrow.getVelocity(), match.rules.bowStrength());
            arrow.remove();
        }
    }

    private boolean push(Player attacker, Player victim, Vector direction, int strength) {
        direction.setY(0);
        if (direction.lengthSquared() < 0.0001) return false;
        victim.setVelocity(direction.normalize().multiply(strength / 100.0).setY(match.rules.movement().hitLift()));
        match.session.recordKnockback(attacker, victim);
        return true;
    }

    // Paper's knockback event supplies the owner of an explosion. Bukkit supplies the actual charge.
    @SuppressWarnings("removal")
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void knockback(EntityKnockbackEvent event) {
        if (!(event.getEntity() instanceof Player victim) || !match.arena.contains(victim.getWorld())) return;
        if (!(event instanceof EntityKnockbackByEntityEvent hit) || !(hit.getSourceEntity() instanceof WindCharge charge)
            || !(charge.getShooter() instanceof Player attacker)
            || !match.active(victim) || !match.active(attacker)
            || (!attacker.equals(victim) && !match.opponents(attacker, victim))) event.setCancelled(true);
    }

    @SuppressWarnings("removal")
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void windCredit(EntityKnockbackByEntityEvent event) {
        if (event.getSourceEntity() instanceof WindCharge charge && charge.getShooter() instanceof Player attacker
            && event.getEntity() instanceof Player victim && match.opponents(attacker, victim)
            && event.getFinalKnockback().clone().subtract(victim.getVelocity()).lengthSquared() > 0) match.session.recordKnockback(attacker, victim);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void launch(ProjectileLaunchEvent event) {
        var projectile = event.getEntity();
        if (!match.arena.contains(projectile.getWorld()) || !(projectile.getShooter() instanceof Player player)) return;
        if (!match.active(player)) {
            event.setCancelled(true);
            return;
        }
        var life = match.life(player);
        if ((projectile instanceof AbstractArrow && match.tick() < life.arrowReady)
            || (projectile instanceof WindCharge && match.tick() < life.windReady)) {
            event.setCancelled(true);
        } else if (projectile instanceof WindCharge && life.perk == Perk.LAUNCHER) {
            projectile.setVelocity(projectile.getVelocity().multiply(match.rules.movement().launcherSpeed()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void launched(ProjectileLaunchEvent event) {
        var projectile = event.getEntity();
        if (!(projectile.getShooter() instanceof Player player) || !match.active(player)) return;
        var life = match.life(player);
        if (projectile instanceof AbstractArrow) life.arrowReady = match.tick() + match.rules.arrowTicks();
        if (projectile instanceof WindCharge) {
            int delay = life.perk == Perk.LAUNCHER ? match.rules.cooldowns().get(Perk.LAUNCHER) : match.rules.windTicks();
            life.windReady = match.tick() + delay;
        }
        projectiles.removeIf(entity -> !entity.isValid());
        projectiles.add(projectile);
        match.api.cosmetics().projectile(player, projectile);
    }

    void clearProjectiles() {
        projectiles.forEach(Entity::remove);
        projectiles.clear();
    }

    private static Player shooter(Entity source) {
        if (source instanceof Player player) return player;
        return source instanceof Projectile projectile && projectile.getShooter() instanceof Player player ? player : null;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        var block = event.getBlockPlaced();
        if (!match.arena.contains(block.getWorld())) return;
        var player = event.getPlayer();
        if (!match.active(player) || block.getType() != match.life(player).side.wool
            || !event.getBlockReplacedState().getType().isAir() || !match.arena.canBuild(block)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void shear(BlockBreakEvent event) {
        var block = event.getBlock();
        if (!match.arena.contains(block.getWorld())) return;
        var player = event.getPlayer();
        if (!match.active(player) || player.getInventory().getItemInMainHand().getType() != Material.SHEARS
            || match.arena.temporary(block)) {
            event.setCancelled(true);
            return;
        }
        boolean wall = match.arena.harvest(block, match.life(player).side);
        if (!wall && (!block.getType().name().endsWith("_WOOL") || !match.arena.canBuild(block))) event.setCancelled(true);
        else event.setDropItems(false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void harvest(BlockBreakEvent event) {
        var player = event.getPlayer();
        var block = event.getBlock();
        if (!match.active(player) || !match.arena.harvest(block, match.life(player).side)) return;
        int yield = match.rules.woolYield();
        var leftover = player.getInventory().addItem(ItemStack.of(block.getType(), yield));
        int collected = yield - leftover.values().stream().mapToInt(ItemStack::getAmount).sum();
        match.arena.regrow(block, match.tick() + match.rules.regrowTicks());
        if (collected > 0) {
            match.session.stat(player.getUniqueId(), "wool_sheared", collected);
            match.tell(player, "sheared", Match.number("wool", collected));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void jump(PlayerToggleFlightEvent event) {
        var player = event.getPlayer();
        if (!event.isFlying() || !match.active(player)) return;
        event.setCancelled(true);
        player.setAllowFlight(false);
        var life = match.life(player);
        if (life.perk != Perk.DOUBLE_JUMP || !life.ready(match.tick())) return;
        player.setVelocity(player.getLocation().getDirection().setY(0)
            .multiply(match.rules.movement().jumpForward()).setY(match.rules.movement().jumpLift()));
        life.perkReady = match.tick() + match.rules.cooldowns().get(life.perk);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void fish(PlayerFishEvent event) {
        var player = event.getPlayer();
        if (!match.arena.contains(player.getWorld())) return;
        var life = match.life(player);
        var hook = event.getHook();
        if (!match.active(player) || life.perk != Perk.GRAPPLE) {
            event.setCancelled(true);
            return;
        }
        if (event.getState() == PlayerFishEvent.State.FISHING) {
            if (!life.ready(match.tick())) event.setCancelled(true);
            else {
                life.clearHook();
                life.hook = hook;
            }
            return;
        }
        if (life.hook != hook) return;
        boolean reeling = switch (event.getState()) {
            case IN_GROUND, REEL_IN, CAUGHT_ENTITY, CAUGHT_FISH -> true;
            default -> false;
        };
        if (!reeling) return;
        if (life.anchor != null && life.ready(match.tick()) && life.anchor.getType().isSolid()) {
            var pull = life.anchor.getLocation().add(.5, .5, .5).toVector().subtract(player.getLocation().toVector());
            var movement = match.rules.movement();
            if (pull.lengthSquared() >= 4 && pull.lengthSquared() <= movement.grappleRange() * movement.grappleRange()) {
                player.setVelocity(pull.normalize().multiply(movement.grapplePull()).add(new Vector(0, movement.grappleLift(), 0)));
                life.perkReady = match.tick() + match.rules.cooldowns().get(life.perk);
            }
        }
        // A reel can pull the owner toward terrain. It cannot pull another entity or produce loot.
        event.setCancelled(true);
        life.clearHook();
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void preventHookingEntities(ProjectileHitEvent event) {
        if (event.getEntity() instanceof FishHook && match.arena.contains(event.getEntity().getWorld())
            && event.getHitEntity() != null) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void anchor(ProjectileHitEvent event) {
        if (event.getEntity() instanceof FishHook hook && hook.getShooter() instanceof Player player
            && match.active(player) && match.life(player).hook == hook && event.getHitBlock() != null) {
            match.life(player).anchor = event.getHitBlock();
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void rescue(PlayerInteractEvent event) {
        var player = event.getPlayer();
        if (!match.active(player) || !event.getAction().isRightClick() || event.getHand() != EquipmentSlot.HAND
            || event.getMaterial() != Material.FEATHER) return;
        var life = match.life(player);
        event.setCancelled(true);
        if (life.perk != Perk.RESCUE || life.rescueUsed || !life.ready(match.tick())
            || !match.arena.rescue(player.getLocation(), life.side.wool, match.tick() + match.rules.rescueTicks())) return;
        player.setVelocity(new Vector());
        player.setFallDistance(0);
        life.rescueUsed = true;
        life.perkReady = match.tick() + match.rules.cooldowns().get(life.perk);
        match.tell(player, "rescued");
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        if (!match.active(event.getPlayer())) return;
        event.deathMessage(null);
        event.setKeepInventory(true);
        event.getDrops().clear();
        event.setDroppedExp(0);
        match.knockout(event.getPlayer());
    }

    @EventHandler
    public void respawn(PlayerRespawnEvent event) {
        if (match.life(event.getPlayer()) != null) event.setRespawnLocation(match.respawnLocation(event.getPlayer()));
    }

    @EventHandler
    public void postRespawn(PlayerPostRespawnEvent event) { match.respawned(event.getPlayer()); }

    @EventHandler
    public void explosion(EntityExplodeEvent event) {
        if (match.arena.contains(event.getLocation().getWorld())) event.blockList().clear();
    }

    @EventHandler
    public void blockExplosion(BlockExplodeEvent event) {
        if (match.arena.contains(event.getBlock().getWorld())) event.blockList().clear();
    }

    @EventHandler
    public void hunger(FoodLevelChangeEvent event) { event.setCancelled(true); }

    @EventHandler
    public void drop(PlayerDropItemEvent event) { event.setCancelled(true); }

    @EventHandler
    public void pickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player) event.setCancelled(true);
    }

    @EventHandler
    public void pickupArrow(PlayerPickupArrowEvent event) { event.setCancelled(true); }
}
