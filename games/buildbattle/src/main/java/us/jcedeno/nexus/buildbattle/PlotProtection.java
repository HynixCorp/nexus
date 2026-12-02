package us.jcedeno.nexus.buildbattle;

import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.entity.Display;
import org.bukkit.entity.Firework;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import us.jcedeno.nexus.buildbattle.PlotBounds.Cell;

/** Validates edits as a unit before updating plot accounting at MONITOR. */
final class PlotProtection implements Listener {
    private static final Set<Material> FORBIDDEN = Set.of(Material.TNT, Material.COMMAND_BLOCK,
        Material.CHAIN_COMMAND_BLOCK, Material.REPEATING_COMMAND_BLOCK, Material.STRUCTURE_BLOCK,
        Material.STRUCTURE_VOID, Material.JIGSAW, Material.SPAWNER, Material.TRIAL_SPAWNER,
        Material.NETHER_PORTAL, Material.END_PORTAL, Material.END_PORTAL_FRAME,
        Material.END_GATEWAY, Material.BARRIER, Material.LIGHT);

    private static final Set<Material> REDSTONE = Set.of(Material.REDSTONE_WIRE, Material.REDSTONE_BLOCK,
        Material.REDSTONE_TORCH, Material.REDSTONE_WALL_TORCH, Material.REPEATER, Material.COMPARATOR,
        Material.OBSERVER, Material.PISTON, Material.STICKY_PISTON, Material.LEVER, Material.TRIPWIRE,
        Material.TRIPWIRE_HOOK, Material.TARGET, Material.LECTERN, Material.DAYLIGHT_DETECTOR,
        Material.DROPPER, Material.DISPENSER, Material.HOPPER, Material.CRAFTER,
        Material.SCULK_SENSOR, Material.CALIBRATED_SCULK_SENSOR, Material.LIGHTNING_ROD);

    private static final Set<Material> PLACEMENT_ITEMS = Set.of(Material.WATER_BUCKET, Material.LAVA_BUCKET,
        Material.BUCKET, Material.REDSTONE, Material.STRING, Material.WHEAT_SEEDS, Material.BEETROOT_SEEDS,
        Material.PUMPKIN_SEEDS, Material.MELON_SEEDS, Material.TORCHFLOWER_SEEDS, Material.PITCHER_POD,
        Material.CARROT, Material.POTATO, Material.COCOA_BEANS, Material.GLOW_BERRIES, Material.SWEET_BERRIES);

    private final Function<Player, Plot> editable;
    private final Predicate<Player> guessMode;
    private final BuildSettings.PlotRules rules;

    PlotProtection(Function<Player, Plot> editable, Predicate<Player> guessMode, BuildSettings.PlotRules rules) {
        this.editable = editable;
        this.guessMode = guessMode;
        this.rules = rules;
    }

    static boolean safe(Material block) { return block.isBlock() && !FORBIDDEN.contains(block); }
    static boolean safeItem(Material item) {
        return safe(item) || PLACEMENT_ITEMS.contains(item);
    }

    static boolean ambientEntityAllowed(org.bukkit.entity.Entity entity) {
        return entity instanceof Display || entity instanceof Firework;
    }

    private static boolean redstone(Material block) {
        return REDSTONE.contains(block) || Tag.BUTTONS.isTagged(block) || Tag.PRESSURE_PLATES.isTagged(block)
            || Tag.RAILS.isTagged(block);
    }

    private static boolean fluid(BlockData data) {
        return data.getMaterial() == Material.WATER || data.getMaterial() == Material.LAVA
            || data instanceof Waterlogged state && state.isWaterlogged();
    }

    private static List<Block> placed(BlockPlaceEvent event) {
        if (event instanceof BlockMultiPlaceEvent multi) {
            return multi.getReplacedBlockStates().stream().map(BlockState::getBlock).toList();
        }
        return List.of(event.getBlockPlaced());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void place(BlockPlaceEvent event) {
        var player = event.getPlayer();
        var plot = editable.apply(player);
        if (plot == null || !event.canBuild()) {
            event.setCancelled(true);
            return;
        }
        var world = player.getWorld();
        int redstone = plot.redstone.size();
        int fluids = plot.fluids.size();
        for (var block : placed(event)) {
            var material = block.getType();
            if (!plot.allows(block, world) || !safe(material) || guessMode.test(player) && Tag.ALL_SIGNS.isTagged(material)) {
                event.setCancelled(true);
                return;
            }
            var cell = Cell.of(block);
            redstone += (redstone(material) ? 1 : 0) - (plot.redstone.contains(cell) ? 1 : 0);
            fluids += (fluid(block.getBlockData()) ? 1 : 0) - (plot.fluids.contains(cell) ? 1 : 0);
        }
        if (redstone > rules.redstone() || fluids > rules.fluids()) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void placedBlocks(BlockPlaceEvent event) {
        var plot = editable.apply(event.getPlayer());
        if (plot == null) return;
        for (var block : placed(event)) {
            var data = block.getBlockData();
            plot.record(Cell.of(block), !data.getMaterial().isAir(), redstone(data.getMaterial()), fluid(data));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void breakBlock(BlockBreakEvent event) {
        var plot = editable.apply(event.getPlayer());
        if (plot == null || !plot.allows(event.getBlock(), event.getPlayer().getWorld())) {
            event.setCancelled(true);
        } else {
            event.setDropItems(false);
            event.setExpToDrop(0);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void broken(BlockBreakEvent event) {
        var plot = editable.apply(event.getPlayer());
        if (plot != null) plot.record(Cell.of(event.getBlock()), false, false, false);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void empty(PlayerBucketEmptyEvent event) {
        var plot = editable.apply(event.getPlayer());
        if (plot == null || !plot.allows(event.getBlock(), event.getPlayer().getWorld())
            || event.getBucket() != Material.WATER_BUCKET && event.getBucket() != Material.LAVA_BUCKET
            || !plot.fluids.contains(Cell.of(event.getBlock())) && plot.fluids.size() >= rules.fluids()) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void emptied(PlayerBucketEmptyEvent event) {
        var plot = editable.apply(event.getPlayer());
        var block = event.getBlock();
        if (plot != null) plot.record(Cell.of(block), true, redstone(block.getType()), true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void fill(PlayerBucketFillEvent event) {
        var plot = editable.apply(event.getPlayer());
        if (plot == null || !plot.allows(event.getBlock(), event.getPlayer().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void filled(PlayerBucketFillEvent event) {
        var plot = editable.apply(event.getPlayer());
        var block = event.getBlock();
        if (plot != null) plot.record(Cell.of(block), block.getBlockData() instanceof Waterlogged,
            redstone(block.getType()), false);
    }

    static boolean inside(World world, Plot plot, Location location, boolean builder) {
        return world.equals(location.getWorld()) && plot.bounds.view(location, builder);
    }
}
