package us.jcedeno.nexus.game.world;

import java.util.*;
import org.bukkit.*;
import org.bukkit.block.Block;

/** Finds standing room in loaded columns within a horizontal radius of the preferred position. */
public final class SafeLocations {
    private SafeLocations() {}
    private static final Set<Material> DANGEROUS = Set.of(Material.MAGMA_BLOCK, Material.CACTUS, Material.CAMPFIRE,
        Material.SOUL_CAMPFIRE, Material.POWDER_SNOW, Material.SWEET_BERRY_BUSH, Material.FIRE, Material.SOUL_FIRE,
        Material.WITHER_ROSE, Material.LAVA, Material.POINTED_DRIPSTONE);

    public static Optional<Location> find(Location near, int radius) {
        if (radius < 0 || radius > 64) throw new IllegalArgumentException("radius outside 0..64");
        World world = Objects.requireNonNull(near.getWorld());
        for (int ring = 0; ring <= radius; ring++)
            for (int dx = -ring; dx <= ring; dx++) for (int dz = -ring; dz <= ring; dz++) {
                if (Math.abs(dx) != ring && Math.abs(dz) != ring) continue;
                int x = near.getBlockX() + dx, z = near.getBlockZ() + dz;
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                int y = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
                if (y < world.getMinHeight() || y + 2 >= world.getMaxHeight()) continue;
                Block floor = world.getBlockAt(x, y, z);
                var location = new Location(world, x + 0.5, y + 1, z + 0.5, near.getYaw(), near.getPitch());
                if (floor.getType().isSolid() && !DANGEROUS.contains(floor.getType()) && clear(world.getBlockAt(x, y + 1, z))
                    && clear(world.getBlockAt(x, y + 2, z)) && world.getWorldBorder().isInside(location)) return Optional.of(location);
            }
        return Optional.empty();
    }

    private static boolean clear(Block block) {
        return block.isPassable() && !block.isLiquid() && !DANGEROUS.contains(block.getType());
    }
}
