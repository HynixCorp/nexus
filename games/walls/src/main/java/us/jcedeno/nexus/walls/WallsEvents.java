package us.jcedeno.nexus.walls;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;

final class WallsEvents implements Listener {
    private final WallsMatch match;
    WallsEvents(WallsMatch match) { this.match = match; }

    private boolean allowed(Player p, Location to) {
        return match.fighter(p) && to.getWorld() == match.basin.world
            && (match.combat || match.basin.quadrant(match.side(p), to));
    }

    @EventHandler public void join(PlayerJoinEvent e) { match.joined(e.getPlayer()); }
    @EventHandler public void quit(PlayerQuitEvent e) {
        match.tickets.remove(e.getPlayer().getUniqueId());
        if (match.inLobby()) match.abilities.leftLobby(e.getPlayer());
    }

    @EventHandler(ignoreCancelled = true) public void move(PlayerMoveEvent e) {
        if (e.hasChangedBlock() && match.fighter(e.getPlayer()) && !allowed(e.getPlayer(), e.getTo())) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void teleport(PlayerTeleportEvent e) {
        if (match.fighter(e.getPlayer()) && !allowed(e.getPlayer(), e.getTo())) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void portal(PlayerPortalEvent e) {
        if (match.playing()) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void interact(PlayerInteractEvent e) {
        var b = e.getClickedBlock();
        if (b != null && match.playing() && !allowed(e.getPlayer(), b.getLocation())) e.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true) public void damage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p) || !match.playing()) return;
        if (!match.fighter(p)) e.setCancelled(true);
        else if (e.getDamageSource().getCausingEntity() instanceof Player attacker && !attacker.equals(p)
            && (!match.combat || !match.fighter(attacker) || match.side(attacker) == match.side(p))) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void projectile(ProjectileLaunchEvent e) {
        if (e.getEntity().getShooter() instanceof Player p && match.fighter(p)) match.api.cosmetics().projectile(p, e.getEntity());
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void breakBlock(BlockBreakEvent e) {
        if (!match.playing()) return;
        var p = e.getPlayer();
        if (!allowed(p, e.getBlock().getLocation())) { e.setCancelled(true); return; }
        int core = match.core(e.getBlock());
        if (core < 0) return;
        e.setCancelled(true);
        if (match.combat && core != match.side(p)) match.removeCore(core, p);
    }
    @EventHandler(ignoreCancelled = true) public void place(BlockPlaceEvent e) {
        if (match.playing() && (!allowed(e.getPlayer(), e.getBlock().getLocation()) || match.core(e.getBlock()) >= 0))
            e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void bucket(PlayerBucketEmptyEvent e) {
        if (match.playing() && !allowed(e.getPlayer(), e.getBlock().getLocation())) e.setCancelled(true);
    }

    private boolean protectedBlock(Block b) {
        return match.core(b) >= 0 || (!match.combat && (b.getX() == 0 || b.getZ() == 0));
    }
    @EventHandler(ignoreCancelled = true) public void fluid(BlockFromToEvent e) {
        if (e.getBlock().getWorld() == match.basin.world && protectedBlock(e.getToBlock())) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void extend(BlockPistonExtendEvent e) {
        if (e.getBlock().getWorld() == match.basin.world && (protectedBlock(e.getBlock().getRelative(e.getDirection()))
            || e.getBlocks().stream().anyMatch(b -> protectedBlock(b) || protectedBlock(b.getRelative(e.getDirection()))))) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void retract(BlockPistonRetractEvent e) {
        if (e.getBlock().getWorld() == match.basin.world && e.getBlocks().stream()
            .anyMatch(b -> protectedBlock(b) || protectedBlock(b.getRelative(e.getDirection())))) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void explode(EntityExplodeEvent e) {
        if (e.getLocation().getWorld() == match.basin.world) {
            if (!match.combat) e.setCancelled(true);
            else e.blockList().removeIf(this::protectedBlock);
        }
    }
    @EventHandler(ignoreCancelled = true) public void explode(BlockExplodeEvent e) {
        if (e.getBlock().getWorld() == match.basin.world) {
            if (!match.combat) e.setCancelled(true);
            else e.blockList().removeIf(this::protectedBlock);
        }
    }
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true) public void die(PlayerDeathEvent e) {
        var p = e.getEntity();
        if (!match.fighter(p)) return;
        e.setShowDeathMessages(false);
        match.death(p, e.getDamageSource().getCausingEntity() instanceof Player ? EliminationCause.KILLED : EliminationCause.ENVIRONMENT);
        if (!match.recalling.contains(p.getUniqueId()) || e.getKeepInventory()) return;
        Material tool = switch (match.abilities.role(p)) {
            case BELLFORGE -> Material.MACE;
            case REEDWATCH -> Material.CROSSBOW;
            case DEWKEEPER -> Material.BRUSH;
            default -> Material.AIR;
        };
        var it = e.getDrops().iterator();
        while (it.hasNext()) {
            var item = it.next();
            if (item.getType() == tool) {
                it.remove();
                e.getItemsToKeep().add(item);
                break;
            }
        }
    }
    @EventHandler public void eliminated(ParticipantEliminatedEvent e) { match.eliminated(e); }
    @EventHandler public void respawn(PlayerRespawnEvent e) {
        if (match.side(e.getPlayer()) >= 0) e.setRespawnLocation(match.respawn(e.getPlayer()));
    }
    @EventHandler public void revived(PlayerPostRespawnEvent e) { match.respawned(e.getPlayer()); }
}
