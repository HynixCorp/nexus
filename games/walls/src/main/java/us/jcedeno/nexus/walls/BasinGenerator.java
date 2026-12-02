package us.jcedeno.nexus.walls;

import java.util.Random;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;

/** Mirrored geology keeps useful deposits, cave lengths and harvestable trees fair for every side. */
final class BasinGenerator extends ChunkGenerator {
    static final int SURFACE = 68;
    static final int BOTTOM = SURFACE - 14;
    private final Rules rules;

    BasinGenerator(Rules rules) { this.rules = rules; }

    @Override public Location getFixedSpawnLocation(World world, Random random) {
        return new Location(world, 4.5, SURFACE + 1, 4.5);
    }

    @Override public void generateNoise(WorldInfo world, Random ignored, int cx, int cz, ChunkData data) {
        int home = rules.radius() * 2 / 3;
        long seed = world.getSeed();
        for (int i = 0; i < 16; i++) for (int j = 0; j < 16; j++) {
            int x = Math.abs(cx * 16 + i), z = Math.abs(cz * 16 + j);
            if (Math.max(x, z) > rules.radius()) continue;
            data.setBlock(i, BOTTOM, j, Material.BEDROCK);
            data.setRegion(i, BOTTOM + 1, j, i + 1, SURFACE - 2, j + 1, Material.STONE);
            data.setRegion(i, SURFACE - 2, j, i + 1, SURFACE, j + 1, Material.DIRT);
            data.setBlock(i, SURFACE, j, Math.max(x, z) <= 5 ? Material.POLISHED_TUFF : Material.GRASS_BLOCK);
            if (x == 0 || z == 0) {
                data.setRegion(i, SURFACE + 1, j, i + 1, SURFACE + rules.height() + 1, j + 1, Material.REINFORCED_DEEPSLATE);
                continue;
            }
            // A stepped approach from the meadow joins a winding ore gallery at trial depth.
            int trial = rules.radius() / 2;
            double bend = 2 * Math.sin((x + (seed & 31)) * 0.21);
            if (x >= 5 && Math.abs(z - trial - bend) < 2.4) {
                int depth = Math.min(9, x - 4);
                data.setRegion(i, SURFACE - depth + 1, j, i + 1, Math.min(SURFACE + 1, SURFACE - depth + 5), j + 1, Material.AIR);
            }
            var ore = new Random(seed ^ ((long) x * 97127 + z * 7907));
            for (int y = BOTTOM + 1; y < SURFACE - 2; y++) {
                if (data.getType(i, y, j) != Material.STONE) continue;
                int vein = ore.nextInt(70);
                if (vein < 7) data.setBlock(i, y, j, vein == 0 && y < BOTTOM + 5 ? Material.DIAMOND_ORE
                    : vein < 3 ? Material.IRON_ORE : Material.COAL_ORE);
            }
            if (Math.abs(x - trial) <= 3 && Math.abs(z - trial) <= 3) {
                data.setBlock(i, SURFACE - 9, j, Material.CHISELED_TUFF_BRICKS);
                data.setRegion(i, SURFACE - 8, j, i + 1, SURFACE - 3, j + 1, Material.AIR);
                data.setBlock(i, SURFACE - 3, j, (x + z) % 4 == 0 ? Material.OCHRE_FROGLIGHT : Material.CUT_COPPER);
            }
            if (x < 5 || z < 5 || Math.abs(x - home) <= 4 && Math.abs(z - home) <= 4) continue;
            int tx = Math.floorMod(x + (int)(seed & 3), 9) - 4, tz = Math.floorMod(z + (int)(seed >> 2 & 3), 9) - 4;
            if (Math.abs(tx) <= 2 && Math.abs(tz) <= 2 && Math.abs(tx) + Math.abs(tz) < 4) {
                data.setRegion(i, SURFACE + 4, j, i + 1, SURFACE + 6, j + 1, Material.OAK_LEAVES);
                if (tx == 0 && tz == 0) data.setRegion(i, SURFACE + 1, j, i + 1, SURFACE + 5, j + 1, Material.OAK_LOG);
            }
        }
    }
}
