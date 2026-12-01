package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.HashSet;
import java.util.Set;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.world.ChunkUnloadEvent;

/** Cobweb walls surround the site of a player death. */
final class Webcage extends Rule {
    Webcage() {
        super("webcage", "Webcage", Material.COBWEB, "Cobweb walls surround the site of a player death.");
    }

    private final Set<Block> placed = new HashSet<>();

    @EventHandler(ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        if (!playing(event.getEntity())) return;
        Block center = event.getEntity().getLocation().getBlock();
        int radius = integer("radius", 1, 1, 3);
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                if (Math.max(Math.abs(x), Math.abs(z)) != radius) continue;
                for (int y = 0; y < 2; y++) {
                    if (center.getY() + y >= center.getWorld().getMaxHeight()) continue;
                    if (!center.getWorld().isChunkLoaded((center.getX() + x) >> 4, (center.getZ() + z) >> 4)) continue;
                    Block block = center.getRelative(x, y, z);
                    if (!block.isEmpty()) continue;
                    block.setType(Material.COBWEB, false);
                    placed.add(block);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void replaced(BlockPlaceEvent event) { placed.remove(event.getBlock()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void broken(BlockBreakEvent event) { placed.remove(event.getBlock()); }

    @EventHandler public void unload(ChunkUnloadEvent event) {
        placed.removeIf(block -> {
            if ((block.getX() >> 4) != event.getChunk().getX() || (block.getZ() >> 4) != event.getChunk().getZ()
                    || block.getWorld() != event.getWorld()) return false;
            clear(block);
            return true;
        });
    }

    private void clear(Block block) {
        if (block.getType() == Material.COBWEB) block.setType(Material.AIR, false);
    }

    @Override void stop() {
        placed.forEach(this::clear);
        placed.clear();
    }
}
