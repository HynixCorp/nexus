package us.jcedeno.nexus.bridge;

import java.util.List;
import java.util.Random;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;

final class BridgeGenerator extends ChunkGenerator {
    private static final BiomeProvider PLAINS = new BiomeProvider() {
        @Override public Biome getBiome(WorldInfo world, int x, int y, int z) { return Biome.PLAINS; }
        @Override public List<Biome> getBiomes(WorldInfo world) { return List.of(Biome.PLAINS); }
    };

    @Override public BiomeProvider getDefaultBiomeProvider(WorldInfo world) {
        return PLAINS;
    }

    @Override public Location getFixedSpawnLocation(World world, Random random) {
        return new Location(world, 0.5, world.getSeaLevel() + 1, 0.5);
    }
}
