package us.jcedeno.nexus.defusal;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;
import us.jcedeno.nexus.game.world.WorldReset;

final class Breakwater {
    private static final int FLOOR = 80;
    private static final int HALF_LENGTH = 34;
    private static final int HALF_WIDTH = 21;
    private static final int SPAWN_X = 30;
    private static final int SITE_X = 11;
    private static final int SITE_Z = 13;
    private static final int SITE_RADIUS = 2;

    private final World world;
    private final Plugin plugin;
    private final ChunkLoadQueue<ChunkLoadQueue.Position> chunks;
    private final List<ChunkLoadQueue.Position> tickets = new ArrayList<>();
    private final WorldReset worlds;

    Breakwater(Plugin plugin) {
        this.plugin = plugin;
        worlds = new WorldReset(plugin);
        world = worlds.create("breakwater", new Generator());
        world.setAutoSave(false);
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.SPAWN_PHANTOMS, false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.NATURAL_HEALTH_REGENERATION, false);
        world.setGameRule(GameRules.SHOW_DEATH_MESSAGES, false);
        world.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        world.setGameRule(GameRules.ALLOW_ENTERING_NETHER_USING_PORTALS, false);
        world.setTime(6000);
        var positions = new ArrayList<ChunkLoadQueue.Position>();
        for (int x = -HALF_LENGTH >> 4; x <= HALF_LENGTH >> 4; x++) {
            for (int z = -HALF_WIDTH >> 4; z <= HALF_WIDTH >> 4; z++) {
                positions.add(new ChunkLoadQueue.Position(x, z));
            }
        }
        chunks = new ChunkLoadQueue<>(world, positions, position -> position, 4);
    }

    boolean prepare() {
        chunks.request();
        for (var loaded = chunks.pollReady(); loaded != null; loaded = chunks.pollReady()) {
            var chunk = loaded.job();
            world.addPluginChunkTicket(chunk.x(), chunk.z(), plugin);
            tickets.add(chunk);
        }
        return chunks.exhausted();
    }

    World world() { return world; }

    Location spawn(boolean attacker, int seat) {
        int side = attacker ? -1 : 1;
        return new Location(world, side * SPAWN_X + 0.5, FLOOR + 1, (seat - 2) * 2 + 0.5, 90 * side, 0);
    }

    Location center(DefusalRound.Site site) {
        return new Location(world, SITE_X + 0.5, FLOOR + 1, siteZ(site) + 0.5);
    }

    DefusalRound.Site siteAt(Location position) {
        if (position.getWorld() != world || distanceFromFloor(position) < 0 || distanceFromFloor(position) > 1.5) return null;
        for (var site : DefusalRound.Site.values()) {
            if (center(site).distanceSquared(position) <= SITE_RADIUS * SITE_RADIUS) return site;
        }
        return null;
    }

    boolean playable(Location position) {
        return position.getWorld() == world && Math.abs(position.getBlockX()) < HALF_LENGTH
            && Math.abs(position.getBlockZ()) < HALF_WIDTH && distanceFromFloor(position) >= -1
            && distanceFromFloor(position) <= 6;
    }

    private double distanceFromFloor(Location position) { return position.getY() - FLOOR - 1; }
    private static int siteZ(DefusalRound.Site site) { return site == DefusalRound.Site.A ? -SITE_Z : SITE_Z; }

    void close(Location lobby) {
        world.getPlayers().forEach(player -> player.teleport(lobby));
        tickets.forEach(chunk -> world.removePluginChunkTicket(chunk.x(), chunk.z(), plugin));
        if (world.getPlayers().isEmpty()) {
            try {
                worlds.delete(world).exceptionally(error -> {
                    plugin.getLogger().warning("Could not delete the Breakwater Depot arena: " + error.getMessage());
                    return null;
                });
            } catch (IllegalStateException error) {
                plugin.getLogger().warning(error.getMessage());
            }
        }
    }

    private static final class Generator extends ChunkGenerator {
        @Override public Location getFixedSpawnLocation(World world, Random random) {
            return new Location(world, 0.5, FLOOR + 1, 0.5);
        }

        @Override public void generateNoise(WorldInfo info, Random random, int cx, int cz, ChunkData chunk) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    int wx = (cx << 4) + x;
                    int wz = (cz << 4) + z;
                    if (Math.abs(wx) > HALF_LENGTH || Math.abs(wz) > HALF_WIDTH) continue;
                    chunk.setBlock(x, FLOOR, z, deck(info.getSeed(), wx, wz));
                    int height = coverHeight(wx, wz);
                    for (int y = 1; y <= height; y++) {
                        chunk.setBlock(x, FLOOR + y, z, y == height ? Material.WAXED_CUT_COPPER : Material.TUFF_BRICKS);
                    }
                    // The canopy keeps the arena contained and prevents observers seeing it from above.
                    chunk.setBlock(x, FLOOR + 8, z, Math.floorMod(wx, 9) == 0 ? Material.SEA_LANTERN : Material.TINTED_GLASS);
                }
            }
        }

        private static Material deck(long seed, int x, int z) {
            if (Math.abs(x - SITE_X) <= SITE_RADIUS) {
                if (Math.abs(z + SITE_Z) <= SITE_RADIUS) return Material.ORANGE_TERRACOTTA;
                if (Math.abs(z - SITE_Z) <= SITE_RADIUS) return Material.CYAN_TERRACOTTA;
            }
            if (Math.abs(x) >= SPAWN_X - 2) return x < 0 ? Material.ORANGE_CONCRETE : Material.CYAN_CONCRETE;
            if (Math.abs(z) == 7 || Math.abs(z) == 19) return Material.SMOOTH_STONE;
            return Math.floorMod(seed + x * 31L + z * 17L, 9) == 0 ? Material.POLISHED_ANDESITE : Material.STONE_BRICKS;
        }

        private static int coverHeight(int x, int z) {
            int lane = Math.abs(z);
            if (Math.abs(x) == HALF_LENGTH || lane == HALF_WIDTH) return 7;
            if (lane >= 5 && lane <= 8 && (Math.abs(x) < 10 || x >= 15 && x <= 22)) return 4;
            if ((x >= -23 && x <= -20 || x >= 18 && x <= 20) && (lane <= 2 || lane >= 15 && lane <= 17)) return 3;
            if (x >= -9 && x <= -6 && lane >= 11 && lane <= 14) return 2;
            if (x >= 3 && x <= 5 && lane >= 16 && lane <= 18) return 2;
            if (x >= 3 && x <= 6 && lane >= 1 && lane <= 2) return 2;
            return 0;
        }
    }
}
