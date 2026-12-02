package us.jcedeno.nexus.duels;

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import io.papermc.paper.event.entity.EntityKnockbackEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.event.world.PortalCreateEvent;
import org.bukkit.util.Vector;
import java.util.UUID;

/** Applies arena membership and kit rules to all game-originated Paper events. */
final class DuelEvents implements Listener {
    private final Duels game;

    DuelEvents(Duels game) { this.game = game; }

    @EventHandler public void join(PlayerJoinEvent event) {
        event.joinMessage(null);
        game.join(event.getPlayer());
    }

    @EventHandler public void quit(PlayerQuitEvent event) {
        event.quitMessage(null);
        game.quit(event.getPlayer());
    }

    @EventHandler public void advancement(PlayerAdvancementDoneEvent event) { event.message(null); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void chat(AsyncChatEvent event) {
        event.viewers().removeIf(viewer -> viewer instanceof Player player && !game.hears(event.getPlayer(), player));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        if (event instanceof PlayerTeleportEvent || !event.hasChangedPosition()) return;
        Player player = event.getPlayer();
        var match = game.match(player);
        if (match == null) return;
        var id = game.id(player);
        if (match.active(id) && match.arena.belowFloor(event.getTo())) {
            event.setCancelled(true);
            game.scheduleElimination(player, match);
        } else if (match.phase == DuelMatch.Phase.COUNTDOWN && match.alive.contains(id)
            || match.phase != DuelMatch.Phase.PREPARING && !match.arena.contains(event.getTo())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent event) {
        Player player = event.getPlayer();
        if (game.teleports(player)) return;
        var match = game.match(player);
        boolean pearl = event.getCause() == PlayerTeleportEvent.TeleportCause.ENDER_PEARL
            && game.active(player) && match.arena.contains(event.getTo()) && !match.arena.belowFloor(event.getTo());
        event.setCancelled(!pearl);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void attack(PrePlayerAttackEntityEvent event) {
        var match = game.match(event.getPlayer());
        boolean allowed = game.active(event.getPlayer()) && (event.getAttacked() instanceof Player victim
            ? game.match(victim) == match && match.opponents(game.id(event.getPlayer()), game.id(victim))
            : event.getAttacked() instanceof EnderCrystal && match.kit.crystals()
                && match.arena.contains(event.getAttacked().getLocation()));
        if (!allowed) event.setCancelled(true);
        else if (event.getAttacked() instanceof EnderCrystal crystal) {
            match.crystalOwners.put(crystal.getUniqueId(), game.id(event.getPlayer()));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;
        var match = game.match(victim);
        if (!game.active(victim)) {
            event.setCancelled(true);
            return;
        }
        var direct = event.getDamageSource().getDirectEntity();
        var causing = event.getDamageSource().getCausingEntity();
        UUID victimId = game.id(victim);
        UUID attacker = attacker(match, direct, causing);
        if (direct != null && !match.arena.contains(direct.getLocation())
            || causing instanceof Player source && game.match(source) != match
            || attacker != null && match.side(attacker) == match.side(victimId) && !attacker.equals(victimId)) {
            event.setCancelled(true);
            return;
        }

        boolean scored = attacker != null && match.opponents(attacker, victimId);
        if (match.kit.objective() != DuelRules.Objective.ELIMINATION) {
            event.setCancelled(true);
            if (scored && game.canTag(match, victimId)) {
                game.hit(match, attacker, victimId);
                Player source = game.player(attacker);
                if (source != null) push(source.getLocation(), victim, 0.39 * match.kit.horizontal() * match.mutator.knockback(),
                    0.35 * match.kit.vertical());
            }
            return;
        }

        if (scored && event.getFinalDamage() > 0) {
            game.hit(match, attacker, victimId);
            if (direct instanceof Projectile projectile) match.landed(projectile.getUniqueId());
        }
        if (event.getFinalDamage() >= victim.getHealth()) {
            event.setCancelled(true);
            game.eliminate(victim, scored ? attacker : null);
        }
    }

    private static UUID attacker(DuelMatch match, Entity direct, Entity causing) {
        if (direct instanceof EnderCrystal crystal) return match.crystalOwners.get(crystal.getUniqueId());
        if (direct instanceof Projectile projectile) return match.projectiles.get(projectile.getUniqueId());
        return causing instanceof Player player ? player.getUniqueId() : null;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void knockback(EntityKnockbackEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;
        var match = game.match(victim);
        if (!game.active(victim)) {
            event.setCancelled(true);
            return;
        }
        Vector velocity = event.getKnockback();
        double horizontal = match.kit.horizontal() * match.mutator.knockback();
        event.setKnockback(velocity.setX(velocity.getX() * horizontal).setZ(velocity.getZ() * horizontal)
            .setY(velocity.getY() * match.kit.vertical()));
    }

    @EventHandler public void death(PlayerDeathEvent event) {
        // Server commands and other plugins may bypass the regular cancellable damage path.
        event.deathMessage(null);
        event.setKeepInventory(true);
        event.getDrops().clear();
        event.setDroppedExp(0);
        Player player = event.getPlayer();
        if (game.active(player)) game.eliminate(player, null);
    }

    @EventHandler public void respawn(PlayerRespawnEvent event) {
        event.setRespawnLocation(game.respawn(event.getPlayer()));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void hunger(FoodLevelChangeEvent event) {
        if (event.getEntity() instanceof Player player
            && (!game.active(player) || !game.match(player).kit.hunger())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void regeneration(EntityRegainHealthEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        if (!game.active(player) || !game.match(player).kit.regeneration()
            && (event.getRegainReason() == EntityRegainHealthEvent.RegainReason.SATIATED
                || event.getRegainReason() == EntityRegainHealthEvent.RegainReason.REGEN)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void consume(PlayerItemConsumeEvent event) {
        if (!game.active(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void consumed(PlayerItemConsumeEvent event) {
        if (event.getItem().getType() == Material.POTION) {
            var match = game.match(event.getPlayer());
            if (match != null) match.scores.get(game.id(event.getPlayer())).potions++;
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void interact(PlayerInteractEvent event) {
        if (!game.active(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void interactEntity(PlayerInteractEntityEvent event) { event.setCancelled(true); }

    @EventHandler(ignoreCancelled = true)
    public void drop(PlayerDropItemEvent event) { event.setCancelled(true); }

    @EventHandler(ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) { if (event.getEntity() instanceof Player) event.setCancelled(true); }

    @EventHandler(ignoreCancelled = true)
    public void arrow(PlayerPickupArrowEvent event) { event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void launch(ProjectileLaunchEvent event) {
        Projectile projectile = event.getEntity();
        if (!(projectile.getShooter() instanceof Player player) || !game.active(player)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void launched(ProjectileLaunchEvent event) {
        if (event.getEntity().getShooter() instanceof Player player) game.projectile(player, event.getEntity());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void impact(ProjectileHitEvent event) {
        var projectile = event.getEntity();
        var match = game.match(projectile.getLocation());
        if (match == null || match.phase != DuelMatch.Phase.FIGHTING || !match.projectiles.containsKey(projectile.getUniqueId())) {
            event.setCancelled(true);
            projectile.remove();
            return;
        }
        if (event.getHitEntity() instanceof Player target) {
            UUID owner = match.projectiles.get(projectile.getUniqueId());
            boolean localPotion = projectile instanceof ThrownPotion && game.match(target) == match && game.active(target);
            if (!localPotion && !match.opponents(owner, game.id(target))) {
                event.setCancelled(true);
            } else if (projectile instanceof FishHook) {
                event.setCancelled(true);
                game.hit(match, owner, game.id(target));
                push(projectile.getLocation(), target, 0.35 * match.kit.horizontal(), 0.28 * match.kit.vertical());
                projectile.remove();
            } else if (!(projectile instanceof ThrownPotion)) {
                match.landed(projectile.getUniqueId());
            }
        } else if (event.getHitEntity() instanceof EnderCrystal crystal && match.kit.crystals()) {
            match.crystalOwners.put(crystal.getUniqueId(), match.projectiles.get(projectile.getUniqueId()));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void fish(PlayerFishEvent event) {
        if (!game.active(event.getPlayer()) || event.getState() == PlayerFishEvent.State.CAUGHT_ENTITY
            || event.getState() == PlayerFishEvent.State.CAUGHT_FISH) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void cast(PlayerFishEvent event) {
        if (event.getState() == PlayerFishEvent.State.FISHING) game.projectile(event.getPlayer(), event.getHook());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void splash(PotionSplashEvent event) {
        var match = game.match(event.getEntity().getLocation());
        if (match == null || match.phase != DuelMatch.Phase.FIGHTING
            || !match.projectiles.containsKey(event.getEntity().getUniqueId())) {
            event.setCancelled(true);
            return;
        }
        for (LivingEntity entity : event.getAffectedEntities()) {
            if (!(entity instanceof Player player) || game.match(player) != match || !game.active(player))
                event.setIntensity(entity, 0);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void lingering(LingeringPotionSplashEvent event) { event.setCancelled(true); }

    @EventHandler public void spawned(EntityAddToWorldEvent event) {
        if (event.getEntity() instanceof Player) return;
        var match = game.match(event.getEntity().getLocation());
        if (match != null) match.arena.track(event.getEntity());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void placeEntity(EntityPlaceEvent event) {
        Player player = event.getPlayer();
        if (player == null || !game.active(player) || !(event.getEntity() instanceof EnderCrystal)) {
            event.setCancelled(true);
            return;
        }
        var match = game.match(player);
        if (!match.kit.crystals() || !match.arena.contains(event.getEntity().getLocation())) event.setCancelled(true);
        else match.crystalOwners.put(event.getEntity().getUniqueId(), game.id(player));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        Player player = event.getPlayer();
        var block = event.getBlockPlaced();
        if (!game.active(player) || event instanceof BlockMultiPlaceEvent
            || !game.match(player).arena.buildable(block) || !game.match(player).kit.allowsPlacement(block.getType()))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void placed(BlockPlaceEvent event) {
        var arena = game.match(event.getPlayer()).arena;
        arena.place(event.getBlockPlaced(), event.getBlockReplacedState().getBlockData());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void breaking(BlockBreakEvent event) {
        var match = game.match(event.getPlayer());
        if (!game.active(event.getPlayer()) || !match.arena.buildable(event.getBlock()) || !match.arena.placed(event.getBlock())) {
            event.setCancelled(true);
        } else {
            event.setDropItems(false);
            event.setExpToDrop(0);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void broken(BlockBreakEvent event) { game.match(event.getPlayer()).arena.broken(event.getBlock()); }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void fill(PlayerBucketFillEvent event) { bucket(event); }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void empty(PlayerBucketEmptyEvent event) { bucket(event); }

    private void bucket(PlayerBucketEvent event) {
        var match = game.match(event.getPlayer());
        Block block = event.getBlock();
        if (!game.active(event.getPlayer()) || !match.kit.fluids() || !match.arena.buildable(block))
            event.setCancelled(true);
        else match.arena.remember(block, block.getBlockData());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void flow(BlockFromToEvent event) {
        var match = game.match(event.getBlock().getLocation());
        Block target = event.getToBlock();
        if (match == null || match.phase != DuelMatch.Phase.FIGHTING || !match.kit.fluids() || !match.arena.buildable(target))
            event.setCancelled(true);
        else match.arena.remember(target, target.getBlockData());
    }

    @EventHandler(ignoreCancelled = true)
    public void fluidLevel(FluidLevelChangeEvent event) {
        Block block = event.getBlock();
        var match = game.match(block.getLocation());
        if (match == null || match.phase != DuelMatch.Phase.FIGHTING || !match.kit.fluids() || !match.arena.buildable(block))
            event.setCancelled(true);
        else match.arena.remember(block, block.getBlockData());
    }

    @EventHandler(ignoreCancelled = true)
    public void form(BlockFormEvent event) {
        Block block = event.getBlock();
        var match = game.match(block.getLocation());
        if (match == null || match.phase != DuelMatch.Phase.FIGHTING || !match.kit.fluids() || !match.arena.buildable(block))
            event.setCancelled(true);
        else match.arena.place(block, block.getBlockData());
    }

    @EventHandler(ignoreCancelled = true)
    public void ignite(BlockIgniteEvent event) { event.setCancelled(true); }

    @EventHandler(ignoreCancelled = true)
    public void burn(BlockBurnEvent event) { event.setCancelled(true); }

    @EventHandler(ignoreCancelled = true)
    public void portal(PortalCreateEvent event) { event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void explodeEntity(EntityExplodeEvent event) {
        var match = game.match(event.getLocation());
        if (match == null || match.phase != DuelMatch.Phase.FIGHTING) {
            event.setCancelled(true);
        } else {
            event.blockList().removeIf(block -> !match.arena.buildable(block) || !match.arena.placed(block));
            event.setYield(0);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void explodeBlock(BlockExplodeEvent event) {
        var match = game.match(event.getBlock().getLocation());
        if (match == null || match.phase != DuelMatch.Phase.FIGHTING || !match.kit.crystals()) {
            event.setCancelled(true);
        } else {
            event.blockList().removeIf(block -> !match.arena.buildable(block) || !match.arena.placed(block));
            event.setYield(0);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void click(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        var holder = event.getView().getTopInventory().getHolder();
        if (holder instanceof InventoryView.Holder) event.setCancelled(true);
        else if (holder instanceof LayoutEditor editor) {
            event.setCancelled(true);
            if (event.getClickedInventory() == editor.getInventory()) editor.select(player, event.getRawSlot());
        } else if (!game.active(player) || event.getInventory().getType() != InventoryType.CRAFTING
            || event.getSlotType() == InventoryType.SlotType.CRAFTING || event.getSlotType() == InventoryType.SlotType.RESULT
            || event.getAction() == InventoryAction.DROP_ALL_CURSOR || event.getAction() == InventoryAction.DROP_ONE_CURSOR
            || event.getAction() == InventoryAction.DROP_ALL_SLOT || event.getAction() == InventoryAction.DROP_ONE_SLOT)
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void drag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || !game.active(player)
            || event.getRawSlots().stream().anyMatch(slot -> slot < event.getView().getTopInventory().getSize()))
            event.setCancelled(true);
    }

    private static void push(Location source, Player victim, double horizontal, double vertical) {
        var difference = victim.getLocation().toVector().subtract(source.toVector()).setY(0);
        if (difference.lengthSquared() < 0.0001) difference = victim.getLocation().getDirection().multiply(-1).setY(0);
        if (difference.lengthSquared() < 0.0001) difference = new Vector(1, 0, 0);
        victim.setVelocity(difference.normalize().multiply(horizontal).setY(vertical));
    }
}
