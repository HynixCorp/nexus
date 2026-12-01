package us.jcedeno.nexus.meetup;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;

/** Places each side near its own randomized grid anchor, with dry and distinct spawn positions. */
final class ScatterLayout {
    record Point(int x, int z) {
        int distanceTo(Point other) {
            return Math.max(Math.abs(other.x - x), Math.abs(other.z - z));
        }
    }

    private ScatterLayout() {}

    static List<List<Point>> place(List<Integer> sizes, int radius, Random random, Predicate<Point> open) {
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
            if (chosen.size() != sizes.get(index)) throw new IllegalStateException("Not enough dry Meetup spawn positions");
            positions.add(chosen);
        }
        return List.copyOf(positions);
    }
}
