package us.jcedeno.nexus.woolbattle;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;
import us.jcedeno.nexus.game.world.ChunkLoadQueue.Position;

final class Arena {
    record Cell(int x, int y, int z) {
        static Cell of(Block block) { return new Cell(block.getX(), block.getY(), block.getZ()); }
    }

    record Layout(int floor, int distance, int radius, int buildHeight, int voidDepth) {
        int limit() { return distance + radius + 8; }
        int voidY() { return floor - voidDepth; }

        boolean wall(Cell cell, Side side) {
            return cell.y > floor && cell.y <= floor + 2 &&
                cell.x * side.x + cell.z * side.z == distance + 3 &&
                Math.abs(cell.x * side.z - cell.z * side.x) <= 2;
        }
    }

    static final class Generator extends ChunkGenerator {
        private final Layout layout;

        Generator(Layout layout) { this.layout = layout; }

        @Override public Location getFixedSpawnLocation(World world, Random random) {
            return new Location(world, 0.5, layout.floor + 1, 0.5);
        }

        @Override public void generateNoise(WorldInfo world, Random random, int chunkX, int chunkZ, ChunkData data) {
            for (int dx = 0; dx < 16; dx++) {
                for (int dz = 0; dz < 16; dz++) {
                    int x = chunkX * 16 + dx;
                    int z = chunkZ * 16 + dz;
                    island(data, dx, dz, x, z, layout.radius - 2);
                    for (Side side : Side.values()) {
                        island(data, dx, dz, x - side.x * layout.distance, z - side.z * layout.distance, layout.radius);
                        for (int y = layout.floor + 1; y <= layout.floor + 2; y++) {
                            if (layout.wall(new Cell(x, y, z), side)) data.setBlock(dx, y, dz, side.wool);
                        }
                    }
                }
            }
        }

        private void island(ChunkData data, int dx, int dz, int x, int z, int radius) {
            if (Math.abs(x) > radius || Math.abs(z) > radius) return;
            int r2 = x * x + z * z;
            if (r2 > radius * radius) return;
            data.setBlock(dx, layout.floor, dz, Material.SMOOTH_STONE);
            for (int depth = 1; depth < radius && r2 <= (radius - depth) * (radius - depth); depth++) {
                data.setBlock(dx, layout.floor - depth, dz, Material.STONE_BRICKS);
            }
        }
    }

    private record Edit(Material original, Material temporary, long expires) {}

    private final World world;
    private final Layout layout;
    private final Map<Cell, Edit> edits = new HashMap<>();
    private final ChunkLoadQueue<Position> chunks;

    Arena(World world, Layout layout) {
        this.world = world;
        this.layout = layout;
        var positions = new HashSet<Position>();
        preload(positions, 0, 0);
        for (Side side : Side.values()) preload(positions, side.x * layout.distance, side.z * layout.distance);
        chunks = new ChunkLoadQueue<>(world, positions, position -> position, 4);
    }

    void configure() {
        world.setAutoSave(false);
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.SPAWN_PHANTOMS, false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.SHOW_DEATH_MESSAGES, false);
        world.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        world.setGameRule(GameRules.ALLOW_ENTERING_NETHER_USING_PORTALS, false);
        world.setTime(6000);
        world.getWorldBorder().setCenter(0.5, 0.5);
        world.getWorldBorder().setSize(layout.limit() * 2 + 1);
    }

    private void preload(Set<Position> positions, int x, int z) {
        for (int cx = (x - layout.radius) >> 4; cx <= (x + layout.radius) >> 4; cx++) {
            for (int cz = (z - layout.radius) >> 4; cz <= (z + layout.radius) >> 4; cz++) {
                positions.add(new Position(cx, cz));
            }
        }
    }

    boolean prepare(Plugin plugin) {
        chunks.request();
        for (var next = chunks.pollReady(); next != null; next = chunks.pollReady()) {
            next.chunk().addPluginChunkTicket(plugin);
        }
        return chunks.exhausted();
    }

    boolean contains(World candidate) { return world.equals(candidate); }
    boolean fallen(Location position) { return position.getY() < layout.voidY(); }

    Location spawn(Side side, int seat) {
        int offset = switch (seat) { case 1 -> -2; case 2 -> 2; case 3 -> 1; default -> 0; };
        float yaw = side.x == 0 ? (side.z > 0 ? 180 : 0) : (side.x > 0 ? 90 : -90);
        return new Location(world, side.x * layout.distance + offset * side.z + 0.5, layout.floor + 1,
            side.z * layout.distance + offset * side.x + 0.5, yaw, 0);
    }

    Location gallery() { return new Location(world, 0.5, layout.floor + 5, 0.5); }

    boolean canBuild(Block block) {
        var cell = Cell.of(block);
        if (!inside(cell) || cell.y < layout.voidY() + 1 || cell.y > layout.floor + layout.buildHeight) return false;
        if (cell.y <= layout.floor + 3) {
            for (Side side : Side.values()) {
                int along = cell.x * side.x + cell.z * side.z - layout.distance;
                int across = cell.x * side.z - cell.z * side.x;
                if (along >= -1 && along <= 3 && Math.abs(across) <= 2) return false;
            }
        }
        return !edits.containsKey(cell);
    }

    private boolean inside(Cell cell) {
        return Math.abs(cell.x) <= layout.limit() && Math.abs(cell.z) <= layout.limit();
    }

    boolean harvest(Block block, Side side) {
        return block.getType() == side.wool && layout.wall(Cell.of(block), side) && !edits.containsKey(Cell.of(block));
    }

    void regrow(Block block, long expires) {
        edits.put(Cell.of(block), new Edit(block.getType(), Material.AIR, expires));
    }

    boolean temporary(Block block) { return edits.containsKey(Cell.of(block)); }

    boolean rescue(Location from, Material material, long expires) {
        var floor = new Cell(from.getBlockX(), from.getBlockY() - 1, from.getBlockZ());
        if (floor.y <= layout.voidY() || floor.y >= layout.floor - 1) return false;
        var platform = new HashSet<Cell>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                var cell = new Cell(floor.x + dx, floor.y, floor.z + dz);
                if (!inside(cell) || !world.isChunkLoaded(cell.x >> 4, cell.z >> 4)) continue;
                if (!edits.containsKey(cell) && block(cell).getType().isAir()) platform.add(cell);
            }
        }
        if (!platform.contains(floor)) return false;
        for (Cell cell : platform) {
            edits.put(cell, new Edit(block(cell).getType(), material, expires));
            block(cell).setType(material, false);
        }
        return true;
    }

    void restore(long tick) {
        Iterator<Map.Entry<Cell, Edit>> pending = edits.entrySet().iterator();
        while (pending.hasNext()) {
            var entry = pending.next();
            var edit = entry.getValue();
            var cell = entry.getKey();
            if (edit.expires > tick || !world.isChunkLoaded(cell.x >> 4, cell.z >> 4)) continue;
            var block = block(cell);
            if (block.getType() == edit.temporary) block.setType(edit.original, false);
            pending.remove();
        }
    }

    private Block block(Cell cell) { return world.getBlockAt(cell.x, cell.y, cell.z); }
}
