package us.jcedeno.nexus.skyblock;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import net.kyori.adventure.util.TriState;
import org.bukkit.Chunk;
import org.bukkit.ChunkSnapshot;
import org.bukkit.GameRule;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.Vault;
import org.bukkit.generator.ChunkGenerator;

final class RealmWorld {
    static final int LOBBY_RADIUS = 6;
    static final int TRIAL_RADIUS = 6;
    private static final int GENERATOR_OFFSET = 3;

    final World world;
    final PlotGrid grid;

    @SuppressWarnings("removal") // Paper 26.3 retains these APIs for runtime-created worlds.
    RealmWorld(RealmConfig config) {
        world = new WorldCreator(config.world()).generator(new VoidGenerator(config.grid().surface())).generateStructures(false)
            .keepSpawnLoaded(TriState.FALSE).createWorld();
        if (world == null) throw new IllegalStateException("Could not open the SkyBlock world");
        grid = config.grid();
        world.setViewDistance(config.viewDistance());
        world.setSimulationDistance(config.simulationDistance());
        world.setGameRule(GameRule.PVP, true);
        world.setGameRule(GameRule.SPAWN_RADIUS, 0);
        world.setGameRule(GameRule.DO_FIRE_TICK, false);
        world.setGameRule(GameRule.DO_PATROL_SPAWNING, false);
        world.setGameRule(GameRule.DO_TRADER_SPAWNING, false);
        world.setGameRule(GameRule.PROJECTILES_CAN_BREAK_BLOCKS, false);
        world.setGameRule(GameRule.COMMAND_BLOCKS_ENABLED, false);
        world.setGameRule(GameRule.TNT_EXPLODES, false);
    }

    boolean owns(Location at) {
        return at.getWorld() == world;
    }

    Location location(PlotGrid.Point point) {
        return new Location(world, point.x() + .5, point.y(), point.z() + .5);
    }

    PlotGrid.Point home(int slot) {
        var center = grid.center(slot);
        return new PlotGrid.Point(center.x(), center.y() + 1, center.z());
    }

    PlotGrid.Point trial(int slot) {
        return grid.trial(slot);
    }

    boolean trialContains(int slot, int x, int z) {
        var center = trial(slot);
        return Math.abs(x - center.x()) <= TRIAL_RADIUS && Math.abs(z - center.z()) <= TRIAL_RADIUS;
    }

    Block generator(Island island, boolean basalt) {
        var center = home(island.slot);
        return world.getBlockAt(center.x() + (basalt ? -GENERATOR_OFFSET : GENERATOR_OFFSET), center.y(), center.z());
    }

    boolean fixed(Block block, Island island) {
        var center = grid.center(island.slot);
        int dx = Math.abs(block.getX() - center.x());
        int dz = Math.abs(block.getZ() - center.z());
        if (dx <= 1 && dz <= 1) return block.getY() >= center.y() - 3 && block.getY() <= center.y() + 2;
        return dx == GENERATOR_OFFSET && dz == 0 && block.getY() == center.y();
    }

    boolean safe(Location at) {
        Block feet = at.getBlock();
        Block floor = feet.getRelative(0, -1, 0);
        return floor.getType().isSolid() && floor.getType() != Material.MAGMA_BLOCK && floor.getType() != Material.CACTUS
            && feet.isPassable() && !feet.isLiquid() && feet.getType() != Material.FIRE
            && feet.getRelative(0, 1, 0).isPassable() && !feet.getRelative(0, 1, 0).isLiquid();
    }

    void lobby(Chunk chunk) {
        var center = grid.center(0);
        if (initialized(chunk, center.x(), center.y(), center.z())) return;
        platform(chunk, center.x(), center.y(), center.z(), LOBBY_RADIUS, Material.SMOOTH_STONE, Material.STONE);
        world.setSpawnLocation(location(home(0)));
    }

    void starter(Chunk chunk, Island island, RealmConfig.Starter starter) {
        var center = grid.center(island.slot);
        if (initialized(chunk, center.x(), center.y(), center.z())) return;
        platform(chunk, center.x(), center.y(), center.z(), starter.radius(), starter.top(), starter.fill());
        for (int dx = -starter.radius() + 1; dx < starter.radius(); dx++) {
            for (int dz = -starter.radius() + 1; dz < starter.radius(); dz++) {
                block(chunk, center.x() + dx, center.y() - 2, center.z() + dz).setType(starter.base(), false);
            }
        }
        for (int x = 0; x < 16; x += 4) {
            for (int z = 0; z < 16; z += 4) {
                for (int y = center.y() - 16; y <= center.y() + 16; y += 4) {
                    chunk.getBlock(x, y, z).setBiome(starter.biome());
                }
            }
        }
        for (int dx : new int[]{-GENERATOR_OFFSET, GENERATOR_OFFSET}) {
            block(chunk, center.x() + dx, center.y(), center.z()).setType(Material.POLISHED_ANDESITE, false);
        }
    }

    void chamber(Chunk chunk, int slot) {
        var center = trial(slot);
        int y = center.y() - 1;
        if (initialized(chunk, center.x(), y, center.z())) return;
        platform(chunk, center.x(), y, center.z(), TRIAL_RADIUS, Material.TUFF_BRICKS, Material.CHISELED_TUFF);
        for (int offset = -TRIAL_RADIUS; offset <= TRIAL_RADIUS; offset++) {
            for (int dy = 1; dy <= 3; dy++) {
                for (int edge : new int[]{-TRIAL_RADIUS, TRIAL_RADIUS}) {
                    block(chunk, center.x() + offset, y + dy, center.z() + edge).setType(Material.TUFF_BRICKS, false);
                    block(chunk, center.x() + edge, y + dy, center.z() + offset).setType(Material.TUFF_BRICKS, false);
                }
            }
        }
        for (int offset : new int[]{-4, 4}) {
            block(chunk, center.x() + offset, y + 3, center.z() + 5).setType(Material.SEA_LANTERN, false);
        }
        var vault = (Vault) Material.VAULT.createBlockData();
        vault.setOminous(true);
        block(chunk, center.x(), y + 1, center.z() + 4).setBlockData(vault, false);
    }

    record ChunkValue(Map<String, Integer> blocks, Set<String> devices) {}

    ChunkValue count(ChunkSnapshot chunk, int minY, int maxY, int slot, int radius,
                     Map<Material, Integer> tracked) {
        var counts = new EnumMap<Material, Integer>(Material.class);
        var devices = new HashSet<String>();
        var center = grid.center(slot);
        int x0 = chunk.getX() * 16;
        int z0 = chunk.getZ() * 16;
        int xMax = Math.min(15, center.x() + radius - x0);
        int zMax = Math.min(15, center.z() + radius - z0);
        for (int section = 0; section < (maxY - minY) / 16; section++) {
            if (chunk.isSectionEmpty(section)) continue;
            int y0 = minY + section * 16;
            for (int x = Math.max(0, center.x() - radius - x0); x <= xMax; x++) {
                for (int z = Math.max(0, center.z() - radius - z0); z <= zMax; z++) {
                    for (int y = y0; y < y0 + 16; y++) {
                        Material type = chunk.getBlockType(x, y, z);
                        if (tracked.containsKey(type)) counts.merge(type, 1, Integer::sum);
                        if (type == Material.HOPPER || type == Material.CRAFTER) {
                            devices.add(deviceKey(type, x0 + x, y, z0 + z));
                        }
                    }
                }
            }
        }
        var result = new HashMap<String, Integer>();
        counts.forEach((block, amount) -> result.put(block.name(), amount));
        return new ChunkValue(Map.copyOf(result), Set.copyOf(devices));
    }

    static String deviceKey(Material type, int x, int y, int z) {
        return (x >> 4) + ":" + (z >> 4) + "/" + type.name() + ":" + x + ":" + y + ":" + z;
    }

    private static boolean initialized(Chunk chunk, int x, int y, int z) {
        return block(chunk, x, y - 3, z).getType() == Material.BEDROCK;
    }

    // Write the immutable marker after the platform footprint. A lost unsaved chunk can be rebuilt
    // from its ledger row without issuing starter items again.
    private static void platform(Chunk chunk, int x, int y, int z, int radius, Material top, Material fill) {
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                block(chunk, x + dx, y, z + dz).setType(top, false);
                block(chunk, x + dx, y - 1, z + dz).setType(fill, false);
            }
        }
        block(chunk, x, y - 3, z).setType(Material.BEDROCK, false);
    }

    private static Block block(Chunk chunk, int x, int y, int z) {
        return chunk.getBlock(Math.floorMod(x, 16), y, Math.floorMod(z, 16));
    }

    private static final class VoidGenerator extends ChunkGenerator {
        private final int surface;

        private VoidGenerator(int surface) {
            this.surface = surface;
        }

        @Override
        public Location getFixedSpawnLocation(World world, Random random) {
            return new Location(world, 8.5, surface + 1, 8.5);
        }
    }
}
