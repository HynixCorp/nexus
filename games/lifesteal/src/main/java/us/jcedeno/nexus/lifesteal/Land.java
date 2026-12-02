package us.jcedeno.nexus.lifesteal;

import java.util.*;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.EquipmentSlot;

final class Land implements Listener {
    private final LifestealPlugin game;
    private final Material tool;
    private final int edge, count, maxTrust;
    private final Map<UUID, Location[]> corners = new HashMap<>();
    Land(LifestealPlugin game) {
        this.game = game;
        tool = Material.valueOf(game.getConfig().getString("claims.tool"));
        edge = game.number("claims.max-edge", 1, 512);
        count = game.number("claims.max-per-player", 1, 100);
        maxTrust = game.number("teams.max-trusted", 0, 100);
    }
    Season.Claim at(Location p) {
        if (!game.ready() || p == null) return null;
        return game.season.claims.stream().filter(c -> c.contains(p.getWorld().getUID(), p.getBlockX(), p.getBlockY(), p.getBlockZ())).findFirst().orElse(null);
    }
    private boolean denied(Player p, Location spot) {
        var claim = at(spot);
        return !game.playing(p) || game.combat.spawn(spot) || (claim != null && !claim.allows(p.getUniqueId()));
    }
    boolean create(Player player) {
        UUID id = player.getUniqueId();
        Location[] points = corners.get(id);
        if (points == null || points[0] == null || points[1] == null) return false;
        var a = points[0]; var b = points[1];
        if (!a.getWorld().equals(b.getWorld())) return false;
        var c = new Season.Claim(id, a.getWorld().getUID(),
            Math.min(a.getBlockX(), b.getBlockX()), Math.min(a.getBlockY(), b.getBlockY()), Math.min(a.getBlockZ(), b.getBlockZ()),
            Math.max(a.getBlockX(), b.getBlockX()), Math.max(a.getBlockY(), b.getBlockY()), Math.max(a.getBlockZ(), b.getBlockZ()), new HashSet<>());
        var spawn = a.getWorld().getSpawnLocation();
        var closest = new Location(a.getWorld(), Math.clamp(spawn.getX(), c.x1(), c.x2()+1.0), 0, Math.clamp(spawn.getZ(), c.z1(), c.z2()+1.0));
        if (game.combat.spawn(closest) || c.x2()-c.x1() >= edge || c.y2()-c.y1() >= edge || c.z2()-c.z1() >= edge ||
            game.season.claims.stream().anyMatch(c::intersects) ||
            game.season.claims.stream().filter(o -> o.owner().equals(id)).count() >= count) return false;
        game.season.claims.add(c);
        corners.remove(id);
        return true;
    }
    boolean edit(Player p, String op, UUID target) {
        var c = at(p.getLocation());
        if (c == null || !c.owner().equals(p.getUniqueId())) return false;
        return switch (op) {
            case "unclaim" -> game.season.claims.remove(c);
            case "trust" -> target != null && !target.equals(c.owner()) && c.trusted().size() < maxTrust && c.trusted().add(target);
            case "untrust" -> target != null && c.trusted().remove(target);
            default -> false;
        };
    }
    @EventHandler public void quit(PlayerQuitEvent e) { corners.remove(e.getPlayer().getUniqueId()); }
    @EventHandler public void interact(PlayerInteractEvent e) {
        var block = e.getClickedBlock();
        if (block == null) return;
        var p = e.getPlayer();
        if (e.getHand() == EquipmentSlot.HAND && e.getItem() != null && e.getItem().getType() == tool && game.playing(p)) {
            int index = e.getAction().isLeftClick() ? 0 : 1;
            corners.computeIfAbsent(p.getUniqueId(), ignored -> new Location[2])[index] = block.getLocation();
            e.setCancelled(true);
            game.tell(p, "corner", LifestealPlugin.arg("n", index+1));
        } else if (denied(p, block.getLocation())) {
            e.setUseInteractedBlock(Event.Result.DENY);
            e.setUseItemInHand(Event.Result.DENY);
        }
    }
    @EventHandler(ignoreCancelled = true) public void open(org.bukkit.event.inventory.InventoryOpenEvent e) {
        if (!(e.getPlayer() instanceof Player player)) return;
        var inventory = e.getInventory();
        if (inventory instanceof org.bukkit.inventory.DoubleChestInventory chest) {
            if (blockedInventory(player, chest.getLeftSide()) || blockedInventory(player, chest.getRightSide())) e.setCancelled(true);
        } else if (blockedInventory(player, inventory)) e.setCancelled(true);
    }
    private boolean blockedInventory(Player player, org.bukkit.inventory.Inventory inv) {
        Location location = inv.getLocation();
        return location != null && !(inv.getHolder() instanceof Player) && denied(player, location);
    }
    @EventHandler(ignoreCancelled = true) public void entityUse(PlayerInteractEntityEvent e) {
        if (!(e.getRightClicked() instanceof Player) && denied(e.getPlayer(), e.getRightClicked().getLocation())) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void damageProperty(EntityDamageByEntityEvent e) {
        if ((e.getEntity() instanceof org.bukkit.entity.Hanging || e.getEntity() instanceof org.bukkit.entity.ArmorStand)
            && e.getDamageSource().getCausingEntity() instanceof Player p && denied(p, e.getEntity().getLocation())) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void hanging(org.bukkit.event.hanging.HangingBreakByEntityEvent e) {
        if (e.getRemover() instanceof Player p && denied(p, e.getEntity().getLocation())) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void dispense(BlockDispenseEvent e) {
        if (e.getBlock().getBlockData() instanceof org.bukkit.block.data.Directional d &&
            crosses(e.getBlock(), e.getBlock().getRelative(d.getFacing()))) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void place(BlockPlaceEvent e) {
        if (denied(e.getPlayer(), e.getBlock().getLocation())) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void multi(BlockMultiPlaceEvent e) {
        if (e.getReplacedBlockStates().stream().anyMatch(b -> denied(e.getPlayer(), b.getLocation()))) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void destroy(BlockBreakEvent e) {
        if (denied(e.getPlayer(), e.getBlock().getLocation())) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void bucket(PlayerBucketEmptyEvent e) {
        if (denied(e.getPlayer(), e.getBlock().getLocation())) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void fill(PlayerBucketFillEvent e) {
        if (denied(e.getPlayer(), e.getBlock().getLocation())) e.setCancelled(true);
    }
    private boolean guarded(Block b) { return at(b.getLocation()) != null || game.combat.spawn(b.getLocation()); }
    @EventHandler(ignoreCancelled = true) public void boom(EntityExplodeEvent e) { e.blockList().removeIf(this::guarded); }
    @EventHandler(ignoreCancelled = true) public void boom(BlockExplodeEvent e) { e.blockList().removeIf(this::guarded); }
    @EventHandler(ignoreCancelled = true) public void burn(BlockBurnEvent e) { if (guarded(e.getBlock())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void mob(EntityChangeBlockEvent e) { if (guarded(e.getBlock())) e.setCancelled(true); }
    private boolean crosses(Block a, Block b) {
        return at(a.getLocation()) != at(b.getLocation()) || game.combat.spawn(a.getLocation()) != game.combat.spawn(b.getLocation());
    }
    @EventHandler(ignoreCancelled = true) public void liquid(BlockFromToEvent e) {
        if (crosses(e.getBlock(), e.getToBlock())) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void push(BlockPistonExtendEvent e) {
        if (crosses(e.getBlock(), e.getBlock().getRelative(e.getDirection())) ||
            e.getBlocks().stream().anyMatch(b -> crosses(e.getBlock(), b) || crosses(b, b.getRelative(e.getDirection())))) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void pull(BlockPistonRetractEvent e) {
        if (e.getBlocks().stream().anyMatch(b -> crosses(e.getBlock(), b) || crosses(b, b.getRelative(e.getDirection())))) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void hopper(InventoryMoveItemEvent e) {
        var a = e.getSource().getLocation();
        var b = e.getDestination().getLocation();
        if (a != null && b != null && crosses(a.getBlock(), b.getBlock())) e.setCancelled(true);
    }
}
