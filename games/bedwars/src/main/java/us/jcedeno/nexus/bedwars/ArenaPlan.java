package us.jcedeno.nexus.bedwars;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.bukkit.DyeColor;
import org.bukkit.Material;
import org.bukkit.block.BlockFace;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;

/** The block geometry of a Bed Wars arena, assembled off the server thread. */
final class ArenaPlan {
    enum Colour {
        RED(DyeColor.RED, "redstone"), BLUE(DyeColor.BLUE, "lapis"),
        GREEN(DyeColor.LIME, "emerald"), YELLOW(DyeColor.YELLOW, "gold"),
        AQUA(DyeColor.CYAN, "diamond"), PINK(DyeColor.PINK, "amethyst"),
        WHITE(DyeColor.WHITE, "quartz"), GRAY(DyeColor.GRAY, "netherite");

        final DyeColor dye;
        final String trim;

        Colour(DyeColor dye, String trim) { this.dye = dye; this.trim = trim; }
        Material block(String suffix) { return Material.valueOf(dye.name() + "_" + suffix); }
    }

    record Point(int x, int y, int z) {
        Point offset(int dx, int dy, int dz) { return new Point(x + dx, y + dy, z + dz); }
        Point shift(BlockFace direction, int blocks) {
            return offset(direction.getModX() * blocks, 0, direction.getModZ() * blocks);
        }

        ChunkLoadQueue.Position chunk() { return new ChunkLoadQueue.Position(x >> 4, z >> 4); }
        boolean near(double otherX, double otherY, double otherZ, int radius) {
            return Math.abs(x + 0.5 - otherX) <= radius + 0.5 && Math.abs(z + 0.5 - otherZ) <= radius + 0.5
                && Math.abs(y - otherY) <= radius + 1;
        }
    }

    record Base(Colour colour, Point center, BlockFace inward, Point spawn, Point bed, Point forge,
                Point shop, Point upgrades, Point crafter) {}
    record Write(Point point, Material material) {}
    record Batch(ChunkLoadQueue.Position chunk, List<Write> writes) {}

    final List<Base> bases = new ArrayList<>();
    final List<Point> diamond = new ArrayList<>();
    final List<Point> emerald = new ArrayList<>();
    final List<Point> vaults = new ArrayList<>();
    final List<Batch> batches;

    ArenaPlan(BedWarsSettings settings) {
        var layout = settings.layout();
        var blocks = new LinkedHashMap<ChunkLoadQueue.Position, List<Write>>();
        int y = layout.height() + 1;
        int teams = settings.mode().teams;
        for (int index = 0; index < teams; index++) {
            double angle = index * Math.TAU / teams;
            var centre = ring(layout.teamRadius(), y, angle);
            var inward = direction(centre);
            var right = switch (inward) {
                case NORTH -> BlockFace.EAST;
                case EAST -> BlockFace.SOUTH;
                case SOUTH -> BlockFace.WEST;
                default -> BlockFace.NORTH;
            };
            var colour = Colour.values()[index];
            var shopRow = centre.shift(inward, layout.shopOffset());
            var base = new Base(colour, centre, inward, centre.shift(inward, layout.spawnOffset()),
                centre.shift(inward, layout.bedOffset()), centre.shift(inward, layout.generatorOffset()),
                shopRow.shift(right, layout.shopSide()), shopRow.shift(right, -layout.shopSide()),
                centre.shift(right, layout.shopSide()).shift(inward, layout.crafterOffset()));
            validate(base, layout);
            bases.add(base);
            island(blocks, centre, layout.baseSize(), layout.depth(),
                settings.mode().eggWars() ? Material.END_STONE_BRICKS : Material.SMOOTH_STONE, colour.block("TERRACOTTA"));
            if (settings.mode().eggWars()) {
                write(blocks, base.bed().offset(0, -1, 0), Material.CRYING_OBSIDIAN);
                write(blocks, base.forge().offset(0, -1, 0), Material.RAW_IRON_BLOCK);
                write(blocks, base.crafter(), Material.SMITHING_TABLE);
            } else if (settings.mutator().forge() != null) {
                write(blocks, base.crafter(), Material.CRAFTER);
            }
            var gem = ring(layout.diamondRadius(), y, angle + Math.PI / teams);
            if (!settings.mode().eggWars()) diamond.add(gem);
            island(blocks, gem, layout.diamondSize(), layout.depth(), Material.DEEPSLATE_BRICKS,
                settings.mode().eggWars() ? Material.PURPUR_BLOCK : Material.DIAMOND_BLOCK);
        }
        if (layout.teamRadius() - layout.diamondRadius() <= layout.baseSize() + layout.diamondSize()
            || layout.diamondRadius() <= layout.midSize() + layout.diamondSize()
            || layout.voidOffset() <= layout.lower()) {
            throw new IllegalArgumentException("Bed Wars islands and void or build bounds overlap");
        }
        island(blocks, new Point(0, y, 0), layout.midSize(), layout.depth(), Material.POLISHED_DEEPSLATE, Material.EMERALD_BLOCK);
        int spread = layout.emeraldSpread();
        if (spread >= layout.midSize()) throw new IllegalArgumentException("Bed Wars emerald generators must fit on mid");
        emerald.add(new Point(-spread, y, 0));
        emerald.add(new Point(spread, y, 0));
        if (settings.mode().eggWars()) {
            diamond.add(new Point(0, y, -spread));
            diamond.add(new Point(0, y, spread));
            for (var point : diamond) write(blocks, point.offset(0, -1, 0), Material.DIAMOND_BLOCK);
        }
        for (Point point : emerald) write(blocks, point.offset(0, -1, 0), Material.EMERALD_BLOCK);
        var vault = settings.mutator().vaults();
        if (vault != null) {
            if (vault.distance() >= layout.midSize() || vault.distance() == spread) {
                throw new IllegalArgumentException("Bed Wars vault location overlaps the edge or an emerald generator");
            }
            for (int index = 0; index < vault.count(); index++) {
                var spot = ring(vault.distance(), y, Math.TAU * index / vault.count() + Math.PI / 2);
                vaults.add(spot);
                write(blocks, spot, Material.VAULT);
            }
        }
        batches = blocks.entrySet().stream().map(entry -> new Batch(entry.getKey(), List.copyOf(entry.getValue()))).toList();
    }

    private static void validate(Base base, BedWarsSettings.Layout layout) {
        for (Point point : List.of(base.spawn(), base.bed().shift(base.inward(), 1), base.forge(), base.shop(),
            base.upgrades(), base.crafter())) {
            if (Math.abs(point.x() - base.center().x()) > layout.baseSize()
                || Math.abs(point.z() - base.center().z()) > layout.baseSize()) {
                throw new IllegalArgumentException("Bed Wars base feature outside island");
            }
        }
        for (Point point : List.of(base.bed(), base.bed().shift(base.inward(), 1))) {
            if (near(point, base.shop(), layout.shopRadius()) || near(point, base.upgrades(), layout.shopRadius())
                || near(point, base.spawn(), layout.spawnRadius()) || near(point, base.forge(), layout.generatorRadius())) {
                throw new IllegalArgumentException("Bed Wars bed overlaps a protected area");
            }
        }
    }

    private static boolean near(Point first, Point second, int radius) {
        return second.near(first.x() + 0.5, first.y(), first.z() + 0.5, radius);
    }

    private static Point ring(int radius, int y, double angle) {
        return new Point((int) Math.round(Math.cos(angle) * radius), y, (int) Math.round(Math.sin(angle) * radius));
    }

    private static BlockFace direction(Point point) {
        if (Math.abs(point.x()) >= Math.abs(point.z())) return point.x() > 0 ? BlockFace.WEST : BlockFace.EAST;
        return point.z() > 0 ? BlockFace.NORTH : BlockFace.SOUTH;
    }

    private static void island(LinkedHashMap<ChunkLoadQueue.Position, List<Write>> blocks, Point center,
                               int size, int depth, Material ground, Material accent) {
        for (int layer = 0; layer < depth; layer++) {
            int extent = Math.max(0, size - layer);
            for (int x = -extent; x <= extent; x++) {
                for (int z = -extent; z <= extent; z++) {
                    if (Math.abs(x) + Math.abs(z) > 2 * extent - 2 && x != 0 && z != 0) continue;
                    var material = layer == 0 && (Math.abs(x) == extent || Math.abs(z) == extent || (x == 0 && z == 0))
                        ? accent : ground;
                    write(blocks, center.offset(x, -1 - layer, z), material);
                }
            }
        }
    }

    private static void write(LinkedHashMap<ChunkLoadQueue.Position, List<Write>> blocks, Point point, Material type) {
        blocks.computeIfAbsent(point.chunk(), key -> new ArrayList<>()).add(new Write(point, type));
    }
}
