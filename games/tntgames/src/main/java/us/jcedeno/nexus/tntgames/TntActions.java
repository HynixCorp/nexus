package us.jcedeno.nexus.tntgames;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Egg;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Snowball;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.TNTPrimeEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerEggThrowEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.inventory.EquipmentSlot;
import us.jcedeno.nexus.game.event.GameEndEvent;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import us.jcedeno.nexus.game.event.ParticipantJoinEvent;

/** Narrows vanilla interactions to the actions the active mode supports. */
final class TntActions implements Listener {
    private final TntMatch match;
    private final Map<UUID, Long> eggReady = new HashMap<>();

    TntActions(TntMatch match) {
        this.match = match;
    }

    @EventHandler
    public void participantJoined(ParticipantJoinEvent event) {
        if (event.session() == match.session) event.participant().player().ifPresent(match::joined);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void spectatorJoined(PlayerJoinEvent event) {
        var player = event.getPlayer();
        if (match.session.currentPhase() == match && match.session.spectators().isSpectator(player)) {
            player.teleport(match.arena.overlook());
        }
    }

    @EventHandler
    public void eliminated(ParticipantEliminatedEvent event) {
        if (event.session() == match.session) match.eliminated(event);
    }

    @EventHandler
    public void ended(GameEndEvent event) {
        if (event.session() == match.session) match.ended(event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void moved(PlayerMoveEvent event) {
        if (event.hasChangedPosition()) match.contact(event.getPlayer(), event.getTo());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void flight(PlayerToggleFlightEvent event) {
        if (!match.fighter(event.getPlayer())) return;
        event.setCancelled(true);
        if (event.isFlying()) match.doubleJump(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player victim) || !inArena(victim)) return;
        event.setCancelled(true);
        if (!(event instanceof EntityDamageByEntityEvent hit) || !(hit.getDamager() instanceof Player attacker)
            || event.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK
            || attacker.equals(victim) || !match.fighter(attacker) || !match.fighter(victim)) return;
        if (match.mode() == TntMode.TNT_TAG) {
            match.pass(attacker, victim);
        } else if (match.mode() == TntMode.PVP_RUN) {
            match.push(attacker, victim, match.settings.rules().meleePush(), 0.33);
        }
    }

    @EventHandler
    public void death(PlayerDeathEvent event) {
        if (!inArena(event.getEntity())) return;
        event.getDrops().clear();
        event.setDroppedExp(0);
        event.deathMessage(null);
        match.forceElimination(event.getEntity());
    }

    @EventHandler
    public void respawn(PlayerRespawnEvent event) {
        if (inArena(event.getPlayer()) && match.session.spectators().isSpectator(event.getPlayer())) {
            event.setRespawnLocation(match.arena.overlook());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void use(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (!inArena(player)) return;
        event.setUseInteractedBlock(Event.Result.DENY);
        if (!event.getAction().isRightClick() || event.getHand() != EquipmentSlot.HAND) return;
        if (!match.fighter(player)) {
            event.setUseItemInHand(Event.Result.DENY);
            return;
        }
        Material type = event.getMaterial();
        boolean vanilla = (match.mode() == TntMode.BOW_SPLEEF && type == Material.BOW)
            || (match.mode() == TntMode.SPLEEF && type == Material.SNOWBALL);
        if (vanilla) {
            event.setUseItemInHand(Event.Result.ALLOW);
            return;
        }
        event.setUseItemInHand(Event.Result.DENY);
        switch (match.mode()) {
            case TNT_RUN -> {
                if (type == Material.WIND_CHARGE) match.wind(player);
            }
            case BOW_SPLEEF -> {
                if (type == Material.BLAZE_POWDER) match.armTripleShot(player);
                if (type == Material.FEATHER) match.repulse(player);
            }
            case SPLEGG -> {
                if (type == Material.GOLDEN_HOE) launchEgg(player);
            }
            default -> { }
        }
    }

    private void launchEgg(Player shooter) {
        UUID id = shooter.getUniqueId();
        if (match.tick() < eggReady.getOrDefault(id, 0L)) return;
        eggReady.put(id, match.tick() + match.settings.rules().eggCooldown());
        shooter.launchProjectile(Egg.class);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void bow(EntityShootBowEvent event) {
        if (match.mode() != TntMode.BOW_SPLEEF || !(event.getEntity() instanceof Player player)
            || !match.fighter(player) || !(event.getProjectile() instanceof Arrow arrow) || !match.shootTriple(player)) return;
        for (double angle : new double[]{-0.17, 0.17}) {
            var velocity = arrow.getVelocity().clone().rotateAroundY(angle);
            player.launchProjectile(Arrow.class, velocity, extra -> extra.setFireTicks(200));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void authorizeLaunch(ProjectileLaunchEvent event) {
        var projectile = event.getEntity();
        if (!match.arena.world().equals(projectile.getWorld())) return;
        if (!(projectile.getShooter() instanceof Player player) || !match.fighter(player)
            || !projectileAllowed(projectile)) {
            event.setCancelled(true);
        } else if (projectile instanceof AbstractArrow arrow) {
            arrow.setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
        }
    }

    private boolean projectileAllowed(Projectile projectile) {
        return switch (match.mode()) {
            case BOW_SPLEEF -> projectile instanceof Arrow;
            case SPLEEF -> projectile instanceof Snowball;
            case SPLEGG -> projectile instanceof Egg;
            default -> false;
        };
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void launched(ProjectileLaunchEvent event) {
        var projectile = event.getEntity();
        if (match.arena.world().equals(projectile.getWorld()) && projectile.getShooter() instanceof Player player) {
            match.projectileLaunched(player, projectile);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void impact(ProjectileHitEvent event) {
        var projectile = event.getEntity();
        if (!match.untrack(projectile)) return;
        boolean accepted = !event.isCancelled();
        event.setCancelled(true);
        projectile.remove();
        if (!accepted || !(projectile.getShooter() instanceof Player player) || !match.fighter(player)) return;
        if (event.getHitBlock() != null && (projectile instanceof Arrow || projectile instanceof Egg)) {
            match.breakFloor(match.arena.tile(event.getHitBlock()), player.getUniqueId());
        } else if (projectile instanceof Snowball && event.getHitEntity() instanceof Player target
            && !player.equals(target) && match.fighter(target)) {
            match.push(player, target, match.settings.rules().snowballPush(), 0.24);
        }
    }

    @EventHandler
    public void noChickens(PlayerEggThrowEvent event) {
        if (inArena(event.getPlayer())) event.setHatching(false);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void shovelDamage(BlockDamageEvent event) {
        if (!inArena(event.getPlayer())) return;
        if (canShovel(event.getPlayer(), match.arena.tile(event.getBlock()))) event.setInstaBreak(true);
        else event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void shovelBreak(BlockBreakEvent event) {
        var player = event.getPlayer();
        if (!inArena(player)) return;
        event.setCancelled(true);
        var tile = match.arena.tile(event.getBlock());
        if (canShovel(player, tile) && match.breakFloor(tile, player.getUniqueId())) {
            match.snowballs(player, match.settings.rules().snowballsPerBlock());
        }
    }

    private boolean canShovel(Player player, FloorArena.Tile tile) {
        return match.mode() == TntMode.SPLEEF && match.fighter(player) && match.arena.intact(tile)
            && player.getInventory().getItemInMainHand().getType() == Material.DIAMOND_SHOVEL;
    }

    @EventHandler
    public void prime(TNTPrimeEvent event) {
        if (match.arena.world().equals(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler
    public void place(BlockPlaceEvent event) {
        if (inArena(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler
    public void food(FoodLevelChangeEvent event) {
        if (event.getEntity() instanceof Player player && inArena(player)) event.setCancelled(true);
    }

    @EventHandler
    public void drop(PlayerDropItemEvent event) {
        if (inArena(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler
    public void pickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && inArena(player)) event.setCancelled(true);
    }

    @EventHandler
    public void swap(PlayerSwapHandItemsEvent event) {
        if (inArena(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler
    public void inventoryClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player && inArena(player) && !match.session.spectators().isSpectator(player)) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void inventoryDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player && inArena(player) && !match.session.spectators().isSpectator(player)) {
            event.setCancelled(true);
        }
    }

    private boolean inArena(Player player) {
        return match.arena.world().equals(player.getWorld());
    }
}
