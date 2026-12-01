package us.jcedeno.nexus.meetup;

import java.util.List;
import java.util.Random;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;

/** Generates a grass plateau with sparse oaks and ponds independently in each chunk. */
final class MeetupTerrain extends ChunkGenerator {
    static final int GROUND = 64;

    private enum Feature { NONE, TREE, POND }

    @Override
    public BiomeProvider getDefaultBiomeProvider(WorldInfo world) {
        return new BiomeProvider() {
            @Override
            public Biome getBiome(WorldInfo info, int x, int y, int z) {
                return Biome.PLAINS;
            }

            @Override
            public List<Biome> getBiomes(WorldInfo info) {
                return List.of(Biome.PLAINS);
            }
        };
    }

    @Override
    public void generateNoise(WorldInfo world, Random random, int x, int z, ChunkData data) {
        int floor = data.getMinHeight();
        data.setRegion(0, floor, 0, 16, floor + 1, 16, Material.BEDROCK);
        data.setRegion(0, floor + 1, 0, 16, GROUND - 3, 16, Material.STONE);
        data.setRegion(0, GROUND - 3, 0, 16, GROUND, 16, Material.DIRT);
        data.setRegion(0, GROUND, 0, 16, GROUND + 1, 16, Material.GRASS_BLOCK);
        switch (feature(world.getSeed(), x, z)) {
            case TREE -> {
                data.setRegion(6, GROUND + 3, 6, 11, GROUND + 5, 11, Material.OAK_LEAVES);
                data.setRegion(7, GROUND + 5, 7, 10, GROUND + 6, 10, Material.OAK_LEAVES);
                data.setRegion(8, GROUND + 1, 8, 9, GROUND + 5, 9, Material.OAK_LOG);
            }
            case POND -> {
                for (int dx = -4; dx <= 4; dx++) {
                    for (int dz = -4; dz <= 4; dz++) {
                        int distance = dx * dx + dz * dz;
                        if (distance > 16) continue;
                        data.setBlock(8 + dx, GROUND, 8 + dz, Material.WATER);
                        data.setBlock(8 + dx, GROUND - 1, 8 + dz,
                            distance <= 8 ? Material.WATER : Material.GRAVEL);
                    }
                }
            }
            case NONE -> { }
        }
    }

    @Override
    public int getBaseHeight(WorldInfo world, Random random, int x, int z, HeightMap map) {
        return GROUND + 1;
    }

    @Override
    public Location getFixedSpawnLocation(World world, Random random) {
        return new Location(world, 0.5, GROUND + 1, 0.5);
    }

    static boolean open(long seed, int x, int z) {
        var feature = feature(seed, x >> 4, z >> 4);
        int dx = (x & 15) - 8;
        int dz = (z & 15) - 8;
        return switch (feature) {
            case TREE -> Math.abs(dx) > 2 || Math.abs(dz) > 2;
            case POND -> dx * dx + dz * dz > 16;
            case NONE -> true;
        };
    }

    private static Feature feature(long seed, int x, int z) {
        if (x >= -1 && x <= 0 && z >= -1 && z <= 0) return Feature.NONE;
        var random = new Random(seed ^ (x * 341873128712L) ^ (z * 132897987541L));
        return switch (random.nextInt(8)) {
            case 0 -> Feature.POND;
            case 1, 2, 3 -> Feature.TREE;
            default -> Feature.NONE;
        };
    }
}
