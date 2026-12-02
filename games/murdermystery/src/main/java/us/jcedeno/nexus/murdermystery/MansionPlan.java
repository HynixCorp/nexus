package us.jcedeno.nexus.murdermystery;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.block.BlockFace;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;

/** A central hall connects two wings of furnished rooms with multiple ways between rooms. */
final class MansionPlan {
    record Point(int x, int y, int z) {}
    record Block(Point point, Material material, BlockFace doorFacing, boolean upperDoor) {}
    record Batch(ChunkLoadQueue.Position chunk, List<Block> blocks) {}

    private final Map<Point, Block> layout = new LinkedHashMap<>();
    final List<Batch> batches;
    final List<Point> spawns;
    final List<Point> gold;
    final Point entrance;
    final int radius;

    MansionPlan(MatchSettings.Mansion settings) {
        int y = settings.height();
        int width = settings.width();
        int depth = settings.depth();
        int hall = settings.corridor() / 2 + 1;
        int left = -(settings.rooms() * width) / 2;
        int right = left + settings.rooms() * width;
        int sides = hall + depth;
        radius = Math.max(right, sides) + 2;
        var spawnPoints = new ArrayList<Point>();
        var goldPoints = new ArrayList<Point>();
        for (int x = left; x <= right; x++) {
            for (int z = -sides; z <= sides; z++) {
                boolean inHall = Math.abs(z) < hall;
                set(x, y, z, inHall && (x + z) % 2 == 0 ? Material.POLISHED_ANDESITE : Material.DARK_OAK_PLANKS);
                set(x, y + 5, z, Material.SPRUCE_PLANKS);
                if (x == left || x == right || Math.abs(z) == sides || Math.abs(z) == hall
                    || !inHall && (x - left) % width == 0) {
                    for (int level = 1; level <= 4; level++) {
                        Material wall = level == 1 || level == 4 ? Material.STRIPPED_DARK_OAK_WOOD : Material.BRICKS;
                        if (Math.abs(z) == sides && level >= 2 && level <= 3 && Math.floorMod(x - left, width) == width / 2) {
                            wall = Material.ORANGE_STAINED_GLASS;
                        }
                        set(x, y + level, z, wall);
                    }
                }
            }
        }
        for (int room = 0; room < settings.rooms(); room++) {
            int start = left + room * width;
            int center = start + width / 2;
            set(center, y + 4, 0, Material.SEA_LANTERN);
            for (int wing : new int[]{-1, 1}) {
                BlockFace facingHall = wing < 0 ? BlockFace.SOUTH : BlockFace.NORTH;
                door(center - 2, y + 1, wing * hall, facingHall);
                door(center + 2, y + 1, wing * hall, facingHall);
                if (room > 0) {
                    door(start, y + 1, wing * (hall + depth / 2), BlockFace.EAST);
                }
                set(center, y + 4, wing * (hall + depth / 2), Material.SEA_LANTERN);
                // Bookshelves form alcoves along the back wall.
                for (int column : new int[]{start + 2, start + width - 2}) {
                    for (int offset = depth - 3; offset < depth; offset++) {
                        for (int layer = 1; layer <= 2; layer++) {
                            set(column, y + layer, wing * (hall + offset), Material.BOOKSHELF);
                        }
                    }
                }
                set(center, y + 1, wing * (hall + depth - 2), Material.SPRUCE_STAIRS);
                for (int x : new int[]{start + 1, center - 1, center + 1, start + width - 1}) {
                    for (int offset : new int[]{2, depth - 2}) {
                        spawnPoints.add(new Point(x, y + 1, wing * (hall + offset)));
                    }
                }
                goldPoints.add(new Point(center, y + 1, wing * (hall + 2)));
                goldPoints.add(new Point(center - 1, y + 1, wing * (hall + depth - 1)));
                goldPoints.add(new Point(center, y + 1, 0));
            }
        }
        entrance = new Point(0, y + 1, 0);
        spawns = List.copyOf(spawnPoints);
        gold = goldPoints.stream().distinct().toList();

        var chunks = new LinkedHashMap<ChunkLoadQueue.Position, List<Block>>();
        layout.forEach((point, block) -> chunks.computeIfAbsent(new ChunkLoadQueue.Position(point.x() >> 4, point.z() >> 4),
            ignored -> new ArrayList<>()).add(block));
        batches = chunks.entrySet().stream().map(entry -> new Batch(entry.getKey(), List.copyOf(entry.getValue()))).toList();
        layout.clear();
    }

    private void set(int x, int y, int z, Material material) {
        var point = new Point(x, y, z);
        layout.put(point, new Block(point, material, null, false));
    }

    private void door(int x, int y, int z, BlockFace facing) {
        var bottom = new Point(x, y, z);
        var top = new Point(x, y + 1, z);
        layout.put(bottom, new Block(bottom, Material.SPRUCE_DOOR, facing, false));
        layout.put(top, new Block(top, Material.SPRUCE_DOOR, facing, true));
    }
}
