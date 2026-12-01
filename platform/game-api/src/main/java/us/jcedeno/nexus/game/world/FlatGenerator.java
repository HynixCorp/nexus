package us.jcedeno.nexus.game.world;

import java.util.Random;
import org.bukkit.Material;
import org.bukkit.generator.*;

/** Flat solid terrain with a configurable top layer at an absolute block Y. */
public final class FlatGenerator extends ChunkGenerator {
    private final int surfaceY;
    private final Material top;
    public FlatGenerator(int surfaceY, Material top) {
        if (!top.isSolid()) throw new IllegalArgumentException("surface must be solid");
        this.surfaceY = surfaceY;
        this.top = top;
    }
    @Override public org.bukkit.Location getFixedSpawnLocation(org.bukkit.World world, Random random) {
        return new org.bukkit.Location(world, 0.5, Math.clamp(surfaceY, world.getMinHeight(), world.getMaxHeight() - 1) + 1, 0.5);
    }
    @Override public void generateNoise(WorldInfo world, Random random, int chunkX, int chunkZ, ChunkData data) {
        int y = Math.clamp(surfaceY, data.getMinHeight(), data.getMaxHeight() - 1);
        data.setRegion(0, data.getMinHeight(), 0, 16, y, 16, Material.STONE);
        data.setRegion(0, y, 0, 16, y + 1, 16, top);
    }
}
