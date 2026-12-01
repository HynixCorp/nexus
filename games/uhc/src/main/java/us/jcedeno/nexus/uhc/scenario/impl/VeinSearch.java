package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** Bounded breadth-first traversal. A caller supplies the world-independent membership test. */
final class VeinSearch {
    record Cell(int x, int y, int z) {}
    private VeinSearch() {}

    static List<Cell> connected(Cell origin, int limit, boolean diagonal, Predicate<Cell> matches) {
        if (limit < 1) return List.of();
        Set<Cell> seen = new HashSet<>();
        List<Cell> result = new ArrayList<>();
        result.add(origin);
        seen.add(origin);
        for (int i = 0; i < result.size() && result.size() < limit; i++) {
            Cell cell = result.get(i);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (!diagonal && Math.abs(dx) + Math.abs(dy) + Math.abs(dz) != 1) continue;
                        Cell next = new Cell(cell.x + dx, cell.y + dy, cell.z + dz);
                        if (seen.add(next) && matches.test(next)) {
                            result.add(next);
                            if (result.size() == limit) return result;
                        }
                    }
                }
            }
        }
        return result;
    }
}
