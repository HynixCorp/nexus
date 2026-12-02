package us.jcedeno.nexus.ctw;

import java.util.List;
import java.util.Random;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;

/** Generates Twin Strands, a symmetric pair of headlands connected by three narrow bridges. */
final class StrandGenerator extends ChunkGenerator {
    static final int FLOOR = 72;
    static final int LENGTH = 27;
    static final int WIDTH = 13;
    static final int ROOM = 17;
    static final int MONUMENT = 20;
    static final int SPAWN = 25;
    final int count;

    StrandGenerator(int count) { this.count = count; }

    static int lane(int index) { return index == 0 ? 8 : -8; }
    static int socket(int index) { return index == 0 ? 1 : -1; }

    @Override public void generateNoise(WorldInfo info, Random random, int cx, int cz, ChunkData chunk) {
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
            int wx = cx * 16 + x, wz = cz * 16 + z;
            int a = Math.abs(wx), b = Math.abs(wz);
            if (a > LENGTH || b > WIDTH || (a < 10 && b > 1 && Math.abs(b - 8) > 1)) continue;
            Side side = wx < 0 ? Side.WEST : Side.EAST;
            Material floor = a < 10 ? Material.POLISHED_TUFF : Material.SMOOTH_SANDSTONE;
            if (a == SPAWN && b <= 2) floor = side.blocks;
            if (a == 10 && b == 0) floor = Material.WAXED_COPPER_BULB;
            if (a == 8 && b == 8) floor = Material.CHISELED_TUFF;
            chunk.setBlock(x, FLOOR - 1, z, Material.TUFF_BRICKS);
            chunk.setBlock(x, FLOOR, z, floor);
            for (int i = 0; i < count; i++) {
                int dx = Math.abs(a - ROOM), dz = Math.abs(wz - lane(i));
                if (dx <= 2 && dz <= 2) {
                    if ((dx == 2 || dz == 2) && !(a == ROOM - 2 && dz == 0)) {
                        chunk.setRegion(x, FLOOR + 1, z, x + 1, FLOOR + 4, z + 1,
                            dx == 2 && dz == 2 ? side.blocks : Material.COPPER_GRATE);
                    }
                    chunk.setBlock(x, FLOOR + 4, z, Material.CUT_COPPER);
                }
                if (wz == socket(i)) {
                    if (a == MONUMENT) chunk.setBlock(x, FLOOR, z, Material.GOLD_BLOCK);
                    if (a == MONUMENT + 1) chunk.setBlock(x, FLOOR, z, side.enemy().wool(i));
                }
            }
        }
    }

    @Override public Location getFixedSpawnLocation(World world, Random random) {
        return new Location(world, .5, FLOOR + 1, .5);
    }

    @Override public BiomeProvider getDefaultBiomeProvider(WorldInfo info) {
        return new BiomeProvider() {
            @Override public Biome getBiome(WorldInfo world, int x, int y, int z) { return Biome.PLAINS; }
            @Override public List<Biome> getBiomes(WorldInfo world) { return List.of(Biome.PLAINS); }
        };
    }
}
