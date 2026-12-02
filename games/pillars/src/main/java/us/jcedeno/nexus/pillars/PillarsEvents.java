package us.jcedeno.nexus.pillars;

import com.destroystokyo.paper.event.entity.EntityKnockbackByEntityEvent;
import org.bukkit.entity.Player;
import org.bukkit.entity.WindCharge;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import us.jcedeno.nexus.proto.v1.GameState;

final class PillarsEvents implements Listener {
    private final PillarsMatch match;

    PillarsEvents(PillarsMatch match) { this.match = match; }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) {
        var player = event.getPlayer();
        if (match.session.spectators().isSpectator(player) && match.session.state() != GameState.GAME_STATE_WAITING)
            player.teleport(match.overlook());
    }

    @EventHandler(priority = EventPriority.LOW)
    public void leave(PlayerQuitEvent event) {
        match.lose(event.getPlayer(), false, EliminationCause.DISCONNECTED);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        if (event.hasChangedPosition() || event.hasChangedOrientation()) match.activity(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void interact(PlayerInteractEvent event) {
        match.activity(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        var b = event.getBlock();
        if (!match.active(event.getPlayer()) || !b.getWorld().equals(match.world)
            || !match.world.getWorldBorder().isInside(b.getLocation())) event.setCancelled(true);
        else match.activity(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void mine(BlockBreakEvent event) {
        var b = event.getBlock();
        if (!match.active(event.getPlayer()) || !b.getWorld().equals(match.world)
            || match.ring.foundation(b.getX(), b.getY(), b.getZ())) event.setCancelled(true);
        else match.activity(event.getPlayer());
    }

    @EventHandler(ignoreCancelled = true)
    public void blast(EntityExplodeEvent event) {
        if (event.getLocation().getWorld().equals(match.world))
            event.blockList().removeIf(b -> match.ring.foundation(b.getX(), b.getY(), b.getZ()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void projectile(ProjectileLaunchEvent event) {
        if (event.getEntity().getShooter() instanceof Player player && match.active(player)) {
            match.activity(player);
            match.api.cosmetics().projectile(player, event.getEntity());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void gust(EntityKnockbackByEntityEvent event) {
        if (event.getEntity() instanceof Player victim && event.getHitBy() instanceof WindCharge charge
            && charge.getShooter() instanceof Player shooter && match.active(victim) && match.active(shooter)
            && event.getKnockback().lengthSquared() > 0) match.session.recordKnockback(shooter, victim);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void hit(EntityDamageByEntityEvent event) {
        if (event.getDamageSource().getCausingEntity() instanceof Player attacker) match.activity(attacker);
    }

    @EventHandler public void death(PlayerDeathEvent event) {
        if (!match.active(event.getPlayer())) return;
        event.getDrops().clear();
        event.setDroppedExp(0);
        event.deathMessage(null);
        match.lose(event.getPlayer(), event.getDamageSource().getDamageType().equals(org.bukkit.damage.DamageType.OUT_OF_WORLD),
            EliminationCause.KILLED);
    }

    @EventHandler public void respawn(PlayerRespawnEvent event) {
        if (match.session.spectators().isSpectator(event.getPlayer())) event.setRespawnLocation(match.overlook());
    }

    @EventHandler public void eliminated(ParticipantEliminatedEvent event) { match.eliminated(event); }
}
