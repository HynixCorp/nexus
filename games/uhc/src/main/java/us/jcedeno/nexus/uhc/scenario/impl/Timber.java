package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.Leaves;

/** Fells connected logs and accelerates the decay of unsupported natural leaves. */
final class Timber extends ChainHarvest {
    Timber() {
        super("timber", "Timber", Material.OAK_LOG, "Fells connected logs and accelerates the decay of unsupported natural leaves.", true);
    }

    private static final List<BlockFace> FACES = List.of(BlockFace.UP, BlockFace.DOWN,
            BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST);

    @Override void afterHarvest(List<Block> logs) {
        int limit = integer("leaf-limit", 96, 0, 256);
        if (limit > 0) later(integer("leaf-delay-ticks", 12, 8, 100), () -> decay(logs, limit));
    }

    private void decay(List<Block> logs, int limit) {
        var frontier = new ArrayDeque<>(logs);
        var seen = new HashSet<>(logs);
        while (!frontier.isEmpty()) {
            Block from = frontier.removeFirst();
            for (BlockFace face : FACES) {
                Block next = from.getRelative(face);
                if (next.getY() < next.getWorld().getMinHeight() || next.getY() >= next.getWorld().getMaxHeight()
                        || !seen.add(next) || !next.getWorld().isChunkLoaded(next.getX() >> 4, next.getZ() >> 4)) continue;
                if (next.getBlockData() instanceof Leaves leaf && !leaf.isPersistent()
                        && leaf.getDistance() == leaf.getMaximumDistance()) {
                    // Vanilla performs the decay event and loot roll. A neighboring live tree stays intact.
                    next.randomTick();
                    frontier.addLast(next);
                    if (--limit == 0) return;
                }
            }
        }
    }
}
