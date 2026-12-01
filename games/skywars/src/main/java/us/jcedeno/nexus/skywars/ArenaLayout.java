package us.jcedeno.nexus.skywars;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.SplittableRandom;

/** Seeded island footprints, ordered so the first teams start far apart. */
record ArenaLayout(Island center, List<Island> spawns, List<Island> sides, int borderSize) {
    enum Tier { SPAWN, SIDE, CENTER }

    record Island(int x, int z, int radius, int palette, long shapeSeed, Tier tier) {
        long distanceSquared(Island other) {
            return distanceSquared(other.x, other.z);
        }

        long distanceSquared(int otherX, int otherZ) {
            long dx = x - otherX;
            long dz = z - otherZ;
            return dx * dx + dz * dz;
        }
    }

    static ArenaLayout generate(long seed, int spawnCount, int spawnRadius, int centerRadius,
                                int sideCount, int sideRadius, int gap, int paletteCount) {
        var random = new SplittableRandom(seed);
        var center = island(0, 0, centerRadius, paletteCount, Tier.CENTER, random);
        int sideRing = Math.max(centerRadius + sideRadius + gap + 2, ringForSpacing(sideCount, sideRadius, gap));
        int ringRadius = centerRadius + spawnRadius + gap + 2;
        if (sideCount > 0) {
            ringRadius = sideRing + sideRadius + spawnRadius + gap + 2;
        }
        ringRadius = Math.max(ringRadius, ringForSpacing(spawnCount, spawnRadius, gap));

        double rotation = random.nextDouble(Math.TAU);
        var ring = new ArrayList<Island>(spawnCount);
        for (int index = 0; index < spawnCount; index++) {
            double angle = rotation + Math.TAU * index / spawnCount;
            ring.add(polarIsland(ringRadius, angle, spawnRadius, paletteCount, Tier.SPAWN, random));
        }

        var sides = new ArrayList<Island>(sideCount);
        for (int index = 0; index < sideCount; index++) {
            double angle = rotation + Math.PI / spawnCount + Math.TAU * index / sideCount;
            sides.add(polarIsland(sideRing, angle, sideRadius, paletteCount, Tier.SIDE, random));
        }

        int extent = ringRadius + spawnRadius;
        return new ArenaLayout(center, widestFirst(ring), List.copyOf(sides), 2 * (extent + gap + 2));
    }

    List<Island> islands() {
        var islands = new ArrayList<Island>(1 + spawns.size() + sides.size());
        islands.add(center);
        islands.addAll(spawns);
        islands.addAll(sides);
        return List.copyOf(islands);
    }

    private static int ringForSpacing(int count, int radius, int gap) {
        // Two blocks of slack absorb rounding each point onto Minecraft's block grid.
        return count < 2 ? 0 : (int) Math.ceil((2 * radius + gap + 2) / (2 * Math.sin(Math.PI / count)));
    }

    private static Island polarIsland(int ring, double angle, int radius, int palettes, Tier tier,
                                      SplittableRandom random) {
        return island((int) Math.round(ring * Math.cos(angle)), (int) Math.round(ring * Math.sin(angle)),
            radius, palettes, tier, random);
    }

    private static Island island(int x, int z, int radius, int palettes, Tier tier, SplittableRandom random) {
        return new Island(x, z, radius, random.nextInt(palettes), random.nextLong(), tier);
    }

    private static List<Island> widestFirst(List<Island> ring) {
        var ordered = new ArrayList<Island>(ring.size());
        ordered.add(ring.removeFirst());
        while (!ring.isEmpty()) {
            Island next = ring.stream().max(Comparator.comparingLong(candidate ->
                ordered.stream().mapToLong(candidate::distanceSquared).min().orElseThrow())).orElseThrow();
            ordered.add(next);
            ring.remove(next);
        }
        return List.copyOf(ordered);
    }
}
