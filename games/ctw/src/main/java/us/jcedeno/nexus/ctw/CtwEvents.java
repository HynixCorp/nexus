package us.jcedeno.nexus.ctw;

import com.destroystokyo.paper.event.entity.EntityKnockbackByEntityEvent;
import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import java.util.HashSet;
import java.util.Set;
import org.bukkit.GameMode;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.WindCharge;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.ItemMergeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.EquipmentSlot;

final class CtwEvents implements Listener {
    private final CtwMatch match;
    private final Set<Block> built = new HashSet<>();
    CtwEvents(CtwMatch match) { this.match = match; }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) { match.entered(event.getPlayer()); }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        match.release(event.getPlayer());
        match.teams.quit(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        if (event.hasChangedPosition()) match.moved(event.getPlayer(), event.getTo());
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void interact(PlayerInteractEvent event) {
        Player p = event.getPlayer();
        Block b = event.getClickedBlock();
        if (!match.arena.world.equals(p.getWorld())) return;
        if (!match.active(p)) { event.setCancelled(true); return; }
        if (event.getHand() != EquipmentSlot.HAND || b == null || event.useInteractedBlock() == org.bukkit.event.Event.Result.DENY) return;
        for (var w : match.objectives.all) if (w.atHome() && b.equals(match.arena.home(w.owner, w.index))) {
            event.setCancelled(true);
            match.take(w, p);
            return;
        }
    }

    private boolean validCapture(BlockPlaceEvent event, Objectives.Wool w) {
        var p = event.getPlayer();
        return w != null && event.getHand() == EquipmentSlot.HAND && p.getInventory().getHeldItemSlot() == Objectives.SLOT
            && event.getItemInHand().getType() == w.material() && event.getBlockPlaced().getType() == w.material()
            && event.getBlockPlaced().equals(match.arena.target(match.side(p), w.index));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        if (!match.arena.world.equals(event.getBlock().getWorld())) return;
        var p = event.getPlayer();
        if (!match.active(p) || !event.canBuild() || event instanceof BlockMultiPlaceEvent
                || !event.getBlockReplacedState().getType().isAir()) { event.setCancelled(true); return; }
        if (validCapture(event, match.objectives.carried(p))) return;
        if (event.getBlockPlaced().getType() != match.side(p).blocks || !match.arena.buildable(event.getBlock()))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void placed(BlockPlaceEvent event) {
        if (!match.active(event.getPlayer()) || !event.canBuild()) return;
        var w = match.objectives.carried(event.getPlayer());
        if (validCapture(event, w)) match.capture(w, event.getPlayer());
        else built.add(event.getBlock());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void dig(BlockBreakEvent event) {
        if (!match.arena.world.equals(event.getBlock().getWorld())) return;
        if (!match.active(event.getPlayer()) || !built.contains(event.getBlock())) event.setCancelled(true);
        else event.setDropItems(false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void broken(BlockBreakEvent event) { built.remove(event.getBlock()); }

    @EventHandler public void explosion(EntityExplodeEvent e) {
        if (match.arena.world.equals(e.getLocation().getWorld())) e.blockList().clear();
    }

    @EventHandler public void explosion(BlockExplodeEvent e) {
        if (match.arena.world.equals(e.getBlock().getWorld())) e.blockList().clear();
    }

    private static Player source(Entity entity) {
        if (entity instanceof Player p) return p;
        return entity instanceof Projectile proj && proj.getShooter() instanceof Player p ? p : null;
    }

    private boolean blocked(Player victim, Player attacker) {
        return !match.vulnerable(victim) || attacker != null && attacker != victim
            && (!match.vulnerable(attacker) || match.side(attacker) == match.side(victim));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void damage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p && match.arena.world.equals(p.getWorld())
                && blocked(p, source(e.getDamageSource().getCausingEntity()))) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void knockback(EntityKnockbackByEntityEvent e) {
        if (e.getEntity() instanceof Player p && match.arena.world.equals(p.getWorld()) && blocked(p, source(e.getHitBy())))
            e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void wind(EntityKnockbackByEntityEvent e) {
        if (e.getHitBy() instanceof WindCharge charge && charge.getShooter() instanceof Player attacker
                && e.getEntity() instanceof Player victim && match.active(victim) && attacker != victim
                && !blocked(victim, attacker) && e.getKnockback().lengthSquared() > 0)
            match.session.recordKnockback(attacker, victim);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void launch(ProjectileLaunchEvent e) {
        if (e.getEntity().getShooter() instanceof Player p && match.arena.world.equals(p.getWorld())
                && !match.vulnerable(p)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void projectile(ProjectileLaunchEvent e) {
        if (e.getEntity().getShooter() instanceof Player p && match.active(p)) match.api.cosmetics().projectile(p, e.getEntity());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void clearLoot(PlayerDeathEvent e) {
        if (!match.active(e.getPlayer())) return;
        e.getDrops().clear();
        e.setKeepInventory(true);
        e.setDroppedExp(0);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void death(PlayerDeathEvent e) { match.die(e.getPlayer()); }

    @EventHandler public void respawn(PlayerRespawnEvent e) {
        if (match.side(e.getPlayer()) != null) e.setRespawnLocation(match.arena.overlook());
    }

    @EventHandler public void respawned(PlayerPostRespawnEvent e) {
        if (match.side(e.getPlayer()) != null) e.getPlayer().setGameMode(GameMode.SPECTATOR);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void drop(PlayerDropItemEvent e) {
        if (!match.arena.world.equals(e.getPlayer().getWorld())) return;
        var w = match.objectives.carried(e.getPlayer());
        if (w != null && e.getItemDrop().getItemStack().getType() == w.material()) {
            e.getItemDrop().remove();
            match.release(e.getPlayer());
        } else e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent e) {
        if (!match.arena.world.equals(e.getItem().getWorld())) return;
        e.setCancelled(true);
        if (!(e.getEntity() instanceof Player p) || !match.active(p)) return;
        for (var w : match.objectives.all) if (e.getItem().equals(w.drop)) {
            if (match.side(p) == w.owner) match.returned(w);
            else match.take(w, p);
            return;
        }
    }

    @EventHandler public void merge(ItemMergeEvent e) {
        if (match.arena.world.equals(e.getEntity().getWorld())) e.setCancelled(true);
    }

    // Fixed kit slots keep the objective out of containers, crafting grids and the off hand.
    @EventHandler public void inventory(InventoryClickEvent e) {
        if (match.arena.world.equals(e.getWhoClicked().getWorld())) e.setCancelled(true);
    }

    @EventHandler public void drag(InventoryDragEvent e) {
        if (match.arena.world.equals(e.getWhoClicked().getWorld())) e.setCancelled(true);
    }

    @EventHandler public void swap(PlayerSwapHandItemsEvent e) {
        if (match.arena.world.equals(e.getPlayer().getWorld())) e.setCancelled(true);
    }
}
