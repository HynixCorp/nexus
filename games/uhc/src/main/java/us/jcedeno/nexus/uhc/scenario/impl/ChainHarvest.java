package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.ArrayList;
import java.util.List;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockDropItemEvent;

/** Routes additional breaks through Paper for protection checks, tool wear, XP and drop listeners. */
abstract class ChainHarvest extends Rule {
    private boolean harvesting;
    private final boolean tree;
    ChainHarvest(String id, String name, Material icon, String summary, boolean tree) {
        super(id, name, icon, summary);
        this.tree = tree;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void harvest(BlockDropItemEvent event) {
        Player player = event.getPlayer();
        if (harvesting || !playing(player)) return;
        Material type = event.getBlockState().getType();
        Material tool = player.getInventory().getItemInMainHand().getType();
        if (tree) {
            if (!Tag.LOGS.isTagged(type) || (flag("require-axe", true) && !tool.name().endsWith("_AXE"))) return;
        } else if (!player.isSneaking() || !OreTypes.isOre(type) || !tool.name().endsWith("_PICKAXE")) return;

        Block block = event.getBlock();
        World world = block.getWorld();
        var origin = new VeinSearch.Cell(block.getX(), block.getY(), block.getZ());
        var cells = VeinSearch.connected(origin, integer("max-blocks", tree ? 64 : 32, 1, 128), tree, cell ->
                cell.y() >= world.getMinHeight() && cell.y() < world.getMaxHeight()
                && world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4)
                && world.getBlockAt(cell.x(), cell.y(), cell.z()).getType() == type);
        List<Block> broken = new ArrayList<>();
        broken.add(block);
        harvesting = true;
        try {
            for (int i = 1; i < cells.size(); i++) {
                if (player.isDead() || player.getInventory().getItemInMainHand().getType() != tool) break;
                var cell = cells.get(i);
                Block next = world.getBlockAt(cell.x(), cell.y(), cell.z());
                if (next.getType() == type && player.breakBlock(next)) broken.add(next);
            }
        } finally {
            harvesting = false;
        }
        afterHarvest(broken);
    }

    void afterHarvest(List<Block> broken) {}
}
