package us.jcedeno.nexus.uhc.world;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Location;
import org.bukkit.World;
import us.jcedeno.nexus.uhc.world.ScatterGeometry.Point;

/** Searches preloaded chunk snapshots and returns safe team placements on the server thread. */
public final class ScatterSearch {
    private final World world;
    private final int count;
    private final int minDistance;
    private final int attemptLimit;
    private final Collection<Point> occupied;
    private CompletableFuture<List<Surface>> pending;
    private Point preferred;
    private List<Location> result;
    private int attempts;

    /** Groups up to a full Red vs Blue side in one chunk. */
    public ScatterSearch(World world, int count, int minDistance, int attemptLimit, Collection<Point> occupied) {
        this(world, count, minDistance, attemptLimit, occupied, null);
    }

    /** Tries the preferred chunk first before sampling the wider border. */
    public ScatterSearch(World world, int count, int minDistance, int attemptLimit, Collection<Point> occupied, Point preferred) {
        this.world = world;
        this.count = count;
        this.minDistance = minDistance;
        this.attemptLimit = attemptLimit;
        this.occupied = List.copyOf(occupied);
        this.preferred = preferred;
    }

    /** Polls outstanding work. Null means another tick is needed. An empty result means no safe placement. */
    public List<Location> tick() {
        if (result != null) {
            return result;
        }
        if (pending != null) {
            if (!pending.isDone()) {
                return null;
            }
            List<Surface> found = pending.join();
            pending = null;
            if (!found.isEmpty()) {
                result = found.stream().map(p -> new Location(world, p.x + 0.5, p.y, p.z + 0.5)).toList();
                return result;
            }
        }
        double diameter = world.getWorldBorder().getSize();
        for (int sampled = 0; sampled < 16 && attempts < attemptLimit; sampled++, attempts++) {
            Point point = preferred == null ? ScatterGeometry.sample(ThreadLocalRandom.current(), diameter, 4) : preferred;
            boolean isPreferred = preferred != null;
            preferred = null;
            if (!isPreferred && !ScatterGeometry.separated(point, occupied, minDistance)) {
                continue;
            }
            attempts++;
            int minY = world.getMinHeight();
            int maxY = world.getMaxHeight();
            pending = world.getChunkAtAsync(point.chunkX(), point.chunkZ(), true)
                    .thenApply(chunk -> chunk.getChunkSnapshot(true, false, false))
                    .thenApplyAsync(snapshot -> find(snapshot, point, diameter, minY, maxY));
            return null;
        }
        if (attempts == attemptLimit) {
            result = List.of();
        }
        return result;
    }

    /** True once any requested chunk and its detached snapshot have finished processing. */
    public boolean idle() { return pending == null || pending.isDone(); }

    private List<Surface> find(ChunkSnapshot snapshot, Point point, double diameter, int minY, int maxY) {
        var candidates = new ArrayList<Surface>();
        int baseX = snapshot.getX() * 16;
        int baseZ = snapshot.getZ() * 16;
        double radius = diameter / 2 - 1;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int worldX = baseX + x;
                int worldZ = baseZ + z;
                if (Math.abs(worldX + .5) >= radius || Math.abs(worldZ + .5) >= radius) {
                    continue;
                }
                if (!ScatterGeometry.separated(new Point(worldX, worldZ), occupied, minDistance)) {
                    continue;
                }
                int y = Math.min(maxY - 3, snapshot.getHighestBlockYAt(x, z));
                while (y > minY && snapshot.getBlockType(x, y, z).isAir()) {
                    y--;
                }
                if (MatchWorlds.safeGround(snapshot.getBlockType(x, y, z))
                        && snapshot.getBlockType(x, y + 1, z).isAir()
                        && snapshot.getBlockType(x, y + 2, z).isAir()) {
                    candidates.add(new Surface(worldX, y + 1, worldZ));
                }
            }
        }
        if (candidates.size() < count) {
            return List.of();
        }
        candidates.sort(Comparator.comparingInt(surface -> surface.distanceTo(point)));
        return List.copyOf(candidates.subList(0, count));
    }

    private record Surface(int x, int y, int z) {
        int distanceTo(Point point) {
            int dx = x - point.x();
            int dz = z - point.z();
            return dx * dx + dz * dz;
        }
    }
}
