package us.jcedeno.nexus.game.world;

import org.bukkit.generator.ChunkGenerator;

/** Empty overworld generator for procedural arenas. */
public final class VoidChunkGenerator extends ChunkGenerator {
    @Override public org.bukkit.Location getFixedSpawnLocation(org.bukkit.World world, java.util.Random random) {
        return new org.bukkit.Location(world, 0.5, world.getSeaLevel() + 1, 0.5);
    }
}
