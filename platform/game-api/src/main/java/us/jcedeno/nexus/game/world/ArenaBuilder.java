package us.jcedeno.nexus.game.world;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;
import org.bukkit.*;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitRunnable;

/** Lazy block plans executed on the main thread under a per-tick write budget. Use empty space in a disposable world. */
public final class ArenaBuilder {
    private record BlockEdit(int x, int y, int z, Material type) {}
    private final Plugin plugin;
    private final int budget;
    public ArenaBuilder(Plugin plugin, int blocksPerTick) {
        this.plugin = plugin;
        if (blocksPerTick < 1) throw new IllegalArgumentException("positive write budget required");
        budget = blocksPerTick;
    }

    public CompletableFuture<Arena> circularPlatform(Location floor, int radius, int players) {
        check(radius, players, 2);
        return build(floor, ring(floor, radius - 1, players), List.of(), disc(floor, radius, Material.SMOOTH_STONE));
    }

    /** Outer player islands with personal chests and a central loot island. */
    public CompletableFuture<Arena> islands(Location floor, int radius, int players, int islandRadius) {
        if (islandRadius < 2 || islandRadius > 32) throw new IllegalArgumentException("island radius outside 2..32");
        check(radius, players, islandRadius * 2 + 3);
        if (players > 1 && 2 * radius * Math.sin(Math.PI / players) < islandRadius * 2 + 3)
            throw new IllegalArgumentException("Increase island separation");
        var spawns = ring(floor, radius, players);
        var chests = new ArrayList<Location>();
        var shapes = Stream.<Stream<BlockEdit>>builder();
        shapes.add(disc(floor, islandRadius + 1, Material.STONE_BRICKS));
        addChest(shapes, chests, floor.clone().add(1, 1, 0));
        for (var spawn : spawns) {
            var surface = spawn.clone().subtract(0, 1, 0);
            shapes.add(disc(surface, islandRadius, Material.GRASS_BLOCK));
            for (int depth = 1; depth <= islandRadius; depth++)
                shapes.add(disc(surface.clone().subtract(0, depth, 0), islandRadius - depth, Material.STONE));
            addChest(shapes, chests, spawn.clone().add(1, 0, 0));
        }
        return build(floor, spawns, chests, sequence(shapes.build()));
    }

    /** Solid playfield, raised starting pedestals and a central ring of loot chests. */
    public CompletableFuture<Arena> pedestalRing(Location floor, int radius, int players) {
        check(radius, players, 6);
        var seats = ring(floor, radius - 2, players);
        var spawns = new ArrayList<Location>();
        var chests = new ArrayList<Location>();
        var shapes = Stream.<Stream<BlockEdit>>builder();
        shapes.add(disc(floor, radius, Material.GRASS_BLOCK));
        for (var seat : seats) {
            shapes.add(Stream.of(edit(seat, Material.QUARTZ_BLOCK)));
            spawns.add(seat.clone().add(0, 1, 0));
        }
        var dais = floor.clone().add(0, 1, 0);
        shapes.add(disc(dais, 3, Material.POLISHED_ANDESITE));
        for (var point : ring(dais, 2, 4)) addChest(shapes, chests, point);
        return build(dais, spawns, chests, sequence(shapes.build()));
    }

    /** Duel floor with a closed perimeter and ceiling. Players spawn facing the center. */
    public CompletableFuture<Arena> enclosed(Location floor, int radius, int height, int players) {
        check(radius, players, 3);
        if (height < 3 || height > 64) throw new IllegalArgumentException("arena height must be 3..64");
        int cx = floor.getBlockX(), y = floor.getBlockY(), cz = floor.getBlockZ();
        var edits = IntStream.rangeClosed(-radius, radius).boxed().flatMap(x ->
            IntStream.rangeClosed(-radius, radius).boxed().flatMap(z -> {
                var column = Math.abs(x) == radius || Math.abs(z) == radius ? IntStream.rangeClosed(0, height) : IntStream.of(0, height);
                return column.mapToObj(dy -> new BlockEdit(cx + x, y + dy, cz + z, dy == height ? Material.GLASS : Material.STONE_BRICKS));
            }));
        return build(floor, ring(floor, radius - 2, players), List.of(), edits);
    }

    /** Advance one shape at a time without flattening a whole field into the stream iterator's buffer. */
    private static Stream<BlockEdit> sequence(Stream<Stream<BlockEdit>> shapes) {
        var plans = shapes.iterator();
        var iterator = new Iterator<BlockEdit>() {
            private Iterator<BlockEdit> current = Collections.emptyIterator();
            public boolean hasNext() {
                while (!current.hasNext() && plans.hasNext()) current = plans.next().iterator();
                return current.hasNext();
            }
            public BlockEdit next() {
                if (!hasNext()) throw new NoSuchElementException();
                return current.next();
            }
        };
        return StreamSupport.stream(Spliterators.spliteratorUnknownSize(iterator, Spliterator.ORDERED), false);
    }

    private static void check(int radius, int players, int minimum) {
        if (radius < minimum || radius > 512 || players < 1 || players > 256)
            throw new IllegalArgumentException("invalid arena size or player count");
    }

    private static List<Location> ring(Location floor, int radius, int count) {
        var points = new ArrayList<Location>(count);
        var occupied = new HashSet<Location>();
        for (int i = 0; i < count; i++) {
            double angle = 2 * Math.PI * i / count;
            var location = new Location(floor.getWorld(), floor.getBlockX() + Math.round(radius * Math.cos(angle)) + 0.5,
                floor.getBlockY() + 1, floor.getBlockZ() + Math.round(radius * Math.sin(angle)) + 0.5);
            if (!occupied.add(location.toBlockLocation())) throw new IllegalArgumentException("spawn ring is too small");
            location.setYaw((float) Math.toDegrees(angle) + 90);
            points.add(location);
        }
        return points;
    }

    private static BlockEdit edit(Location loc, Material type) {
        return new BlockEdit(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), type);
    }

    private static void addChest(Stream.Builder<Stream<BlockEdit>> shapes, List<Location> chests, Location chest) {
        shapes.add(Stream.of(edit(chest, Material.CHEST)));
        chests.add(chest.toBlockLocation());
    }

    private static Stream<BlockEdit> disc(Location center, int radius, Material type) {
        int cx = center.getBlockX(), y = center.getBlockY(), cz = center.getBlockZ();
        return IntStream.rangeClosed(-radius, radius).boxed().flatMap(x -> {
            int extent = (int) Math.sqrt(radius * radius - x * x);
            return IntStream.rangeClosed(-extent, extent).mapToObj(z -> new BlockEdit(cx + x, y, cz + z, type));
        });
    }

    private CompletableFuture<Arena> build(Location floor, List<Location> spawns, List<Location> chests, Stream<BlockEdit> changes) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("start arena on main thread");
        World world = Objects.requireNonNull(floor.getWorld());
        var center = floor.toBlockLocation().add(0.5, 1, 0.5);
        var result = WorldTasks.<Arena>future(plugin);
        var edits = changes.iterator();
        new BukkitRunnable() {
            BlockEdit next;
            CompletableFuture<Chunk> loading;
            @Override public void run() {
                if (result.isDone()) { cancel(); return; }
                try {
                    if (loading != null) {
                        if (!loading.isDone()) return;
                        loading.join();
                        loading = null;
                    }
                    for (int i = 0; i < budget; i++) {
                        if (next == null && !edits.hasNext()) {
                            result.complete(new Arena(center, spawns, chests));
                            cancel();
                            return;
                        }
                        if (next == null) next = edits.next();
                        if (next.y < world.getMinHeight() || next.y >= world.getMaxHeight())
                            throw new IllegalArgumentException("arena outside build height");
                        int x = next.x >> 4, z = next.z >> 4;
                        if (!world.isChunkLoaded(x, z)) {
                            loading = world.getChunkAtAsync(x, z);
                            return;
                        }
                        world.getBlockAt(next.x, next.y, next.z).setType(next.type, false);
                        next = null;
                    }
                } catch (RuntimeException error) {
                    result.completeExceptionally(error);
                    cancel();
                }
            }
        }.runTaskTimer(plugin, 1, 1);
        return result;
    }
}
