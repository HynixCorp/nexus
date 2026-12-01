package us.jcedeno.nexus.uhc.world;

import java.util.Collection;
import java.util.random.RandomGenerator;

/** Integer horizontal geometry for scatter in a square border. */
public final class ScatterGeometry {
    private ScatterGeometry() {}

    /** Returns a random block inside the border with a margin for nearby team members. */
    public static Point sample(RandomGenerator random, double diameter, int margin) {
        int limit = Math.max(0, (int) Math.floor(diameter / 2.0) - margin);
        return new Point(random.nextInt(-limit, limit + 1), random.nextInt(-limit, limit + 1));
    }

    /** Tests squared Euclidean separation without square roots. */
    public static boolean separated(Point point, Collection<Point> others, int minimum) {
        long threshold = (long) minimum * minimum;
        for (Point other : others) {
            long dx = (long) point.x() - other.x();
            long dz = (long) point.z() - other.z();
            if (dx * dx + dz * dz < threshold) {
                return false;
            }
        }
        return true;
    }

    /** Horizontal block position with correct floor arithmetic for negative coordinates. */
    public record Point(int x, int z) {
        public int chunkX() { return Math.floorDiv(x, 16); }
        public int chunkZ() { return Math.floorDiv(z, 16); }
    }
}
