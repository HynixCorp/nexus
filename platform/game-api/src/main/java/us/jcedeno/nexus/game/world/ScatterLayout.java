package us.jcedeno.nexus.game.world;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;

/** Places each side near its own randomized grid anchor, with dry and distinct spawn positions. */
public final class ScatterLayout {
    /** Horizontal block coordinates. */
    public record Point(int x, int z) {
        /** Returns the Chebyshev distance in blocks. */
        public int distanceTo(Point other) {
            return Math.max(Math.abs(other.x - x), Math.abs(other.z - z));
        }
    }

    private ScatterLayout() {}

    /**
     * Lays out groups within a square border. Supply a seeded RNG for reproducible placement
     * and a predicate that identifies dry, unobstructed columns.
     */
    public static List<List<Point>> place(List<Integer> sizes, int radius, Random random, Predicate<Point> open) {
        if (radius <= 12 || sizes.stream().anyMatch(size -> size < 1))
            throw new IllegalArgumentException("Expected a border radius above 12 and positive group sizes");
        if (sizes.isEmpty()) return List.of();
        int columns = (int) Math.ceil(Math.sqrt(sizes.size()));
        double spacing = 2.0 * (radius - 12) / columns;
        List<Point> anchors = new ArrayList<>();
        for (int row = 0; row < columns; row++) {
            for (int column = 0; column < columns; column++) {
                anchors.add(new Point((int) Math.round((column + 0.5) * spacing - radius + 12),
                    (int) Math.round((row + 0.5) * spacing - radius + 12)));
            }
        }
        Collections.shuffle(anchors, random);
        List<List<Point>> positions = new ArrayList<>(sizes.size());
        Set<Point> occupied = new HashSet<>();
        for (int index = 0; index < sizes.size(); index++) {
            Point anchor = anchors.get(index);
            List<Point> offsets = new ArrayList<>();
            for (int x = -6; x <= 6; x += 2) {
                for (int z = -6; z <= 6; z += 2) {
                    Point candidate = new Point(anchor.x + x, anchor.z + z);
                    if (open.test(candidate)) offsets.add(candidate);
                }
            }
            Collections.shuffle(offsets, random);
            offsets.sort(Comparator.comparingInt(anchor::distanceTo));
            var chosen = offsets.stream().filter(occupied::add).limit(sizes.get(index)).toList();
            if (chosen.size() != sizes.get(index)) throw new IllegalStateException("Not enough open spawn positions");
            positions.add(chosen);
        }
        return List.copyOf(positions);
    }
}
