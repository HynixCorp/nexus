package us.jcedeno.nexus.skywars;

import us.jcedeno.nexus.game.GameSettings;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.event.GameEndEvent;
import us.jcedeno.nexus.core.NexusApi;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Egg;
import org.bukkit.entity.Player;
import org.bukkit.entity.Snowball;
import org.bukkit.entity.SpectralArrow;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerEggThrowEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;

/** Paper event adapter for match protection, projectiles, death, and match statistics. */
final class SkyWarsEvents implements Listener {
    private static final BlockFace[] CHEST_NEIGHBORS =
        {BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST};

    private final SkyWarsMatch match;
    private final Map<UUID, Set<ArenaPlan.Position>> opened = new HashMap<>();

    SkyWarsEvents(SkyWarsMatch match) {
        this.match = match;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) {
        match.joined(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        match.quit(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void respawn(PlayerRespawnEvent event) {
        if (match.arena.ready() && !match.pregame() && match.session.spectators().isSpectator(event.getPlayer())) {
            event.setRespawnLocation(match.arena.overlook());
        } else if (match.pregame()) {
            event.setRespawnLocation(match.lobby);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void protectDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player victim)) {
            return;
        }
        if (!match.fighter(victim)) {
            event.setCancelled(true);
        } else if (event.getDamageSource().getCausingEntity() instanceof Player source && !source.equals(victim)
            && (!match.fighter(source) || match.teammates(source, victim))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void damage(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim) || !match.fighter(victim)
            || !(event.getDamageSource().getCausingEntity() instanceof Player source) || !match.fighter(source)
            || source.equals(victim) || match.teammates(source, victim)) {
            return;
        }
        if (event.getDamager() instanceof Arrow || event.getDamager() instanceof SpectralArrow) {
            match.session.stat(source.getUniqueId(), "arrows_hit", 1);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void projectile(ProjectileHitEvent event) {
        var projectile = event.getEntity();
        if (!match.arena.contains(projectile.getWorld()) || !(projectile instanceof Egg || projectile instanceof Snowball)
            || !(event.getHitEntity() instanceof Player victim)) {
            return;
        }
        event.setCancelled(true);
        var horizontal = projectile.getVelocity().setY(0);
        projectile.remove();
        if (!(projectile.getShooter() instanceof Player source) || !match.fighter(source) || !match.fighter(victim)
            || source.equals(victim) || match.teammates(source, victim)) {
            return;
        }
        if (horizontal.lengthSquared() > 1e-8) {
            horizontal.normalize().multiply(match.settings.knockback());
        } else {
            horizontal.zero();
        }
        var velocity = victim.getVelocity().add(horizontal);
        velocity.setY(Math.max(velocity.getY(), match.settings.knockbackLift()));
        victim.setVelocity(velocity);
        match.session.recordKnockback(source, victim);
    }

    @EventHandler
    public void egg(PlayerEggThrowEvent event) {
        if (match.arena.contains(event.getEgg().getWorld())) {
            event.setHatching(false);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        boolean voidDeath = event.getDamageSource().getDamageType().equals(DamageType.OUT_OF_WORLD);
        var cause = event.getDamageSource().getCausingEntity() instanceof Player
            ? EliminationCause.KILLED : EliminationCause.ENVIRONMENT;
        match.eliminate(event.getEntity(), cause, voidDeath);
    }

    @EventHandler
    public void eliminated(ParticipantEliminatedEvent event) {
        if (event.session() == match.session) {
            try {
                eliminationCosmetic(event);
            } finally {
                match.eliminated(event);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        if (!match.fighter(event.getPlayer())) {
            event.setCancelled(true);
            return;
        }
        Block block = event.getBlockPlaced();
        if (block.getType() == Material.CHEST) {
            for (BlockFace face : CHEST_NEIGHBORS) {
                if (match.arena.isLootChest(block.getRelative(face))) {
                    event.setCancelled(true);
                    return;
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) {
        if (!match.fighter(event.getPlayer()) || match.arena.isLootChest(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void explosion(EntityExplodeEvent event) {
        event.blockList().removeIf(match.arena::isLootChest);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void explosion(BlockExplodeEvent event) {
        event.blockList().removeIf(match.arena::isLootChest);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void hunger(FoodLevelChangeEvent event) {
        if (event.getEntity() instanceof Player player && !match.fighter(player)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void drop(PlayerDropItemEvent event) {
        if (!match.fighter(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && !match.fighter(player)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void interact(PlayerInteractEvent event) {
        if (!match.fighter(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void protectInventory(InventoryOpenEvent event) {
        if (event.getPlayer() instanceof Player player && !match.fighter(player) && event.getInventory().getLocation() != null) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void chestOpened(InventoryOpenEvent event) {
        var location = event.getInventory().getLocation();
        if (!(event.getPlayer() instanceof Player player) || !match.fighter(player) || location == null
            || !match.arena.isLootChest(location.getBlock())) {
            return;
        }
        var position = new ArenaPlan.Position(location.getBlockX(), location.getBlockY(), location.getBlockZ());
        if (opened.computeIfAbsent(player.getUniqueId(), ignored -> new HashSet<>()).add(position)) {
            match.session.stat(player.getUniqueId(), "chests_opened", 1);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent event) {
        if (match.fighter(event.getPlayer()) && event.getTo() != null
            && !match.arena.contains(event.getTo().getWorld())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void teamCommand(PlayerCommandPreprocessEvent event) {
        if (match.cages()) {
            String command = event.getMessage().split(" ", 2)[0].toLowerCase(Locale.ROOT);
            if (command.equals("/team") || command.endsWith(":team")) {
                event.setCancelled(true);
                match.tell(event.getPlayer(), "teams-locked");
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void projectileCosmetic(ProjectileLaunchEvent event) {
        if (event.getEntity().getShooter() instanceof Player player && match.fighter(player)) {
            NexusApi.get().cosmetics().projectile(player, event.getEntity());
        }
    }

    private void eliminationCosmetic(ParticipantEliminatedEvent event) {
        if (event.session() != match.session || event.cause() == EliminationCause.DISQUALIFIED
                || event.cause() == EliminationCause.DISCONNECTED) return;
        event.participant().player().ifPresent(victim -> {
            var at = victim.getLocation();
            var cosmetics = NexusApi.get().cosmetics();
            cosmetics.death(victim, at);
            event.killer().flatMap(Participant::player)
                .ifPresent(killer -> cosmetics.kill(killer, victim, at, true));
        });
    }

    @EventHandler
    public void victoryCosmetic(GameEndEvent event) {
        if (event.session() != match.session || event.winners().isEmpty()) return;
        var online = event.winners().stream().flatMap(winner -> winner.player().stream()).toList();
        if (!online.isEmpty()) {
            var duration = Duration.ofSeconds(GameSettings.of(match.session).integer("game.recycle-seconds", 15, 0, 3600));
            NexusApi.get().cosmetics().victory(online, duration);
        }
    }
}
