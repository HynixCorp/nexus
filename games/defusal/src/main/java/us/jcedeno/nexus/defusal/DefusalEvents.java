package us.jcedeno.nexus.defusal;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import com.destroystokyo.paper.event.player.PlayerStartSpectatingEntityEvent;
import com.destroystokyo.paper.event.player.PlayerStopSpectatingEntityEvent;
import java.util.Locale;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.EquipmentSlot;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;

final class DefusalEvents implements Listener {
    private final DefusalMatch match;

    DefusalEvents(DefusalMatch match) { this.match = match; }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) { match.entered(event.getPlayer()); }

    @EventHandler(priority = EventPriority.LOWEST)
    public void quit(PlayerQuitEvent event) { match.quit(event.getPlayer()); }

    @EventHandler
    public void graceExpired(ParticipantEliminatedEvent event) {
        if (event.cause() == GameSession.EliminationCause.DISCONNECTED) match.disconnected(event.participant().uuid());
        else event.participant().player().ifPresent(match::quit);
    }

    @EventHandler
    public void move(PlayerMoveEvent event) {
        if (!match.playing() || event instanceof PlayerTeleportEvent || !event.hasChangedPosition()) return;
        Player player = event.getPlayer();
        if (match.living(player) && (!match.fighting() || !match.playable(event.getTo()))
                || !match.living(player) && player.getSpectatorTarget() == null) {
            var origin = event.getFrom().clone();
            origin.setYaw(event.getTo().getYaw());
            origin.setPitch(event.getTo().getPitch());
            event.setTo(origin);
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void teleport(PlayerTeleportEvent event) {
        if (match.playing() && event.getCause() == PlayerTeleportEvent.TeleportCause.SPECTATE && !match.cameraChange()) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void startSpectating(PlayerStartSpectatingEntityEvent event) {
        if (match.playing() && !(event.getNewSpectatorTarget() instanceof Player target
            && match.mayWatch(event.getPlayer(), target))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void stopSpectating(PlayerStopSpectatingEntityEvent event) {
        if (match.playing() && !match.cameraChange() && event.getSpectatorTarget() instanceof Player target
            && match.mayWatch(event.getPlayer(), target)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void globalSpectate(PlayerCommandPreprocessEvent event) {
        if (!match.playing()) return;
        var command = event.getMessage().split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        if (command.equals("/spec") || command.endsWith(":spec")) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void interact(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (!match.inArena(player)) return;
        event.setCancelled(true);
        if (event.getHand() == EquipmentSlot.HAND
                && (event.getAction() == Action.RIGHT_CLICK_AIR || event.getAction() == Action.RIGHT_CLICK_BLOCK)) {
            match.use(player, event.getItem());
        }
    }

    @EventHandler
    public void interactEntity(PlayerInteractEntityEvent event) {
        Player player = event.getPlayer();
        if (match.inArena(player)) event.setCancelled(true);
    }

    @EventHandler
    public void bow(EntityShootBowEvent event) {
        if (event.getEntity() instanceof Player player && match.inArena(player)) event.setCancelled(true);
    }

    @EventHandler
    public void grenade(ProjectileHitEvent event) {
        if (match.grenades().land(event.getEntity())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player) || !match.inArena(player)) return;
        if (!match.fighting() || !match.living(player) || !match.combat().allowed(event)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void interruptOnDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player victim && match.inArena(victim) && event.getFinalDamage() > 0) match.interrupt(victim);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        if (!match.inArena(event.getEntity())) return;
        event.deathMessage(null);
        event.getDrops().clear();
        event.setDroppedExp(0);
        event.setKeepInventory(false);
        match.death(event.getEntity());
    }

    @EventHandler
    public void respawn(PlayerRespawnEvent event) {
        if (match.playing()) event.setRespawnLocation(match.respawn());
    }

    @EventHandler
    public void postRespawn(PlayerPostRespawnEvent event) { match.spectate(event.getPlayer()); }

    @EventHandler public void breakBlock(BlockBreakEvent event) {
        if (match.inArena(event.getPlayer())) event.setCancelled(true);
    }
    @EventHandler public void placeBlock(BlockPlaceEvent event) {
        if (match.inArena(event.getPlayer())) event.setCancelled(true);
    }
    @EventHandler public void hunger(FoodLevelChangeEvent event) {
        if (event.getEntity() instanceof Player player && match.inArena(player)) event.setCancelled(true);
    }
    @EventHandler public void pickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && match.inArena(player)) event.setCancelled(true);
    }
    @EventHandler public void drop(PlayerDropItemEvent event) {
        if (!match.inArena(event.getPlayer())) return;
        event.setCancelled(true);
        if (match.gear().id(event.getItemDrop().getItemStack()) != null) match.reload(event.getPlayer());
    }
    @EventHandler public void hand(PlayerSwapHandItemsEvent event) {
        if (!match.inArena(event.getPlayer())) return;
        event.setCancelled(true);
        match.reload(event.getPlayer());
    }
    @EventHandler public void inventory(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player && match.inArena(player)) event.setCancelled(true);
    }
    @EventHandler public void drag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player && match.inArena(player)) event.setCancelled(true);
    }
}
