package us.jcedeno.nexus.hungergames;

import java.util.*;
import org.bukkit.Material;

/** Immutable after construction. All feature writes are indexed by chunk before Paper begins generation. */
final class ArenaPlan {
    record Point(int x, int z) {
        long distanceSq(int px, int pz) {
            return (long)(px - x) * (px - x) + (long)(pz - z) * (pz - z);
        }
    }
    record Block(int x, int y, int z) {}
    record Write(Block block, Material type) {}
    enum Tier { OUTER, CENTER, FEAST }

    static final int FLOOR = 68;
    static final int GALLERY = FLOOR + 26;
    final List<Point> seats;
    final List<Point> supplySites;
    final Point feast;
    final int radius;
    final int ring;
    private final long seed;
    private final Map<Point, List<Write>> writes = new HashMap<>();
    private final Map<Block, Tier> chests = new LinkedHashMap<>();
    private final List<Point> houses = new ArrayList<>();

    ArenaPlan(Rules rules) {
        seed = rules.seed();
        radius = rules.radius();
        ring = Math.max(16, rules.seats() / 2);
        seats = ring(rules.seats(), ring);
        supplySites = rules.modern() == null ? List.of() : ring(rules.modern().dropCount(), ring - 4);
        var random = new Random(seed);
        double offset = random.nextDouble(Math.TAU);
        for (int i = 0; i < rules.houses(); i++) {
            double angle = offset + Math.TAU * i / rules.houses();
            int r = random.nextInt(Math.max(ring + 15, radius / 2), radius - 8);
            houses.add(polar(r, angle));
        }
        feast = polar(ring + 9, offset + Math.PI / rules.houses());
        for (int i = 0; i < rules.trees(); i++) {
            Point p = new Point(random.nextInt(-radius, radius), random.nextInt(-radius, radius));
            long d = p.distanceSq(0, 0);
            if (d < (ring + 6) * (ring + 6) || d > (radius - 4) * (radius - 4) ||
                    p.distanceSq(feast.x, feast.z) < 64 || houses.stream().anyMatch(h -> h.distanceSq(p.x, p.z) < 81))
                continue;
            tree(p, random.nextInt(4, 7));
        }
        houses.forEach(this::house);
        for (int x = -5; x <= 5; x++) for (int z = -5; z <= 5; z++) {
            int edge = Math.max(Math.abs(x), Math.abs(z));
            put(x, GALLERY, z, edge == 5 ? Material.SMOOTH_STONE : Material.GLASS);
            if (edge == 5) put(x, GALLERY + 1, z, Material.OAK_FENCE);
        }
        for (Point p : seats) put(p.x, FLOOR + 1, p.z, Material.CHISELED_STONE_BRICKS);
        for (int x = -4; x <= 4; x++) for (int z = -4; z <= 4; z++) {
            int edge = Math.max(Math.abs(x), Math.abs(z));
            put(x, FLOOR + 1, z, Material.POLISHED_ANDESITE);
            if (edge <= 2) put(x, FLOOR + 2, z, Material.GOLD_BLOCK);
        }
        for (Point p : ring(8, 4)) chest(p.x, FLOOR + 2, p.z, Tier.CENTER);
        for (Point p : ring(4, 2)) chest(p.x, FLOOR + 3, p.z, Tier.CENTER);
        for (Point p : ring(4, 2)) chest(feast.x + p.x, FLOOR + 1, feast.z + p.z, Tier.FEAST);
    }

    static List<Point> ring(int count, int radius) {
        List<Point> points = new ArrayList<>();
        for (int i = 0; i < count; i++) points.add(polar(radius, Math.TAU * i / count));
        return List.copyOf(points);
    }

    private static Point polar(int radius, double angle) {
        return new Point((int)Math.round(radius * Math.cos(angle)), (int)Math.round(radius * Math.sin(angle)));
    }

    List<Write> writes(int cx, int cz) { return writes.getOrDefault(new Point(cx, cz), List.of()); }
    Tier tier(Block pos) { return chests.get(pos); }

    int height(int x, int z) {
        double distance = Math.hypot(x, z);
        if (distance <= ring + 4 || feast.distanceSq(x, z) < 49) return FLOOR;
        double waves = 2.3 * Math.sin((x + (seed & 65535)) * 0.08) + 2.1 * Math.cos((z + (seed >>> 16 & 65535)) * 0.06);
        double blend = Math.min(1, (distance - ring - 4) / 8.0);
        for (Point house : houses) {
            double scale = (Math.sqrt(house.distanceSq(x, z)) - 5) / 6.0;
            blend = Math.min(blend, Math.max(0, scale));
        }
        return FLOOR + (int)Math.round(waves * blend);
    }

    private void put(int x, int y, int z, Material material) {
        writes.computeIfAbsent(new Point(x >> 4, z >> 4), ignored -> new ArrayList<>())
            .add(new Write(new Block(x, y, z), material));
    }

    private void chest(int x, int y, int z, Tier tier) {
        put(x, y, z, Material.CHEST);
        chests.put(new Block(x, y, z), tier);
    }

    private void tree(Point p, int height) {
        int y = height(p.x, p.z);
        for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) {
            if (Math.abs(dx) + Math.abs(dz) > 3) continue;
            put(p.x + dx, y + height - 1, p.z + dz, Material.OAK_LEAVES);
            put(p.x + dx, y + height, p.z + dz, Material.OAK_LEAVES);
        }
        for (int dy = 1; dy < height; dy++) put(p.x, y + dy, p.z, Material.OAK_LOG);
        put(p.x, y + height + 1, p.z, Material.OAK_LEAVES);
    }

    private void house(Point p) {
        for (int dx = -3; dx <= 3; dx++) for (int dz = -3; dz <= 3; dz++) {
            int x = p.x + dx, z = p.z + dz;
            put(x, FLOOR, z, Material.COBBLESTONE);
            put(x, FLOOR + 4, z, Material.SPRUCE_PLANKS);
            if (Math.abs(dx) != 3 && Math.abs(dz) != 3) continue;
            for (int dy = 1; dy <= 3; dy++) {
                if (dz == -3 && dx == 0 && dy < 3) continue;
                put(x, FLOOR + dy, z, dy == 2 && (dx == 0 || dz == 0) ? Material.GLASS : Material.OAK_PLANKS);
            }
        }
        chest(p.x - 2, FLOOR + 1, p.z + 2, Tier.OUTER);
        chest(p.x + 2, FLOOR + 1, p.z, Tier.OUTER);
    }
}
