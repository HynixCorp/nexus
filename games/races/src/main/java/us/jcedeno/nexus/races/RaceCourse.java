package us.jcedeno.nexus.races;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import us.jcedeno.nexus.game.world.ChunkLoadQueue.Position;

final class RaceCourse {
    private static final int FLOOR = 80;
    private static final int DROP_START = 112;
    private static final int DROP_BOTTOM = 64;
    private static final int SHAFT_STRIDE = 16;

    record Tile(int x, int y, int z) {
        Location above(World world) { return new Location(world, x + 0.5, y + 1, z + 0.5); }
        Location center(World world) { return new Location(world, x + 0.5, y + 0.5, z + 0.5); }
        Position chunk() { return new Position(x >> 4, z >> 4); }
    }

    record Gate(int minX, int maxX, int floor, int minZ, int maxZ) {
        boolean crosses(Location location) {
            return location.getBlockX() >= minX && location.getBlockX() <= maxX
                && location.getBlockZ() >= minZ && location.getBlockZ() <= maxZ
                && location.getY() >= floor + 0.9 && location.getY() < floor + 1.5;
        }

        Tile middle() { return new Tile((minX + maxX) / 2, floor, (minZ + maxZ) / 2); }
    }

    enum TrapKind { PISTON, LAVA, ARROWS, GUST }
    record Trap(TrapKind kind, Tile control, int z) {}
    record WindPad(Tile tile, Tile target) {}

    final Map<Tile, Material> blocks = new LinkedHashMap<>();
    final List<Gate> gates = new ArrayList<>();
    final List<Tile> starts = new ArrayList<>();
    final List<Trap> traps = new ArrayList<>();
    final List<WindPad> windPads = new ArrayList<>();
    final List<Gate> itemBoxes = new ArrayList<>();
    private final Random random;
    private final Tile gallery;

    RaceCourse(RaceSettings settings) {
        random = new Random(settings.seed());
        switch (settings.mode()) {
            case DROPPER -> dropper(settings.shafts());
            case DEATHRUN -> deathrun(settings.deathrun().sections());
            case PARKOUR -> parkour(settings.parkour().sections());
            case BOAT -> boat();
        }
        Tile first = starts.getFirst();
        gallery = new Tile(first.x() - 9, first.y() + 4, first.z() - 7);
        fill(gallery.x() - 3, gallery.x() + 3, gallery.y(), gallery.z() - 3, gallery.z() + 3, Material.SMOOTH_QUARTZ);
        rectangle(gallery.x() - 3, gallery.x() + 3, gallery.y() + 1, gallery.z() - 3, gallery.z() + 3, Material.GLASS);
    }

    Location gallery(World world) { return gallery.above(world); }

    Location start(World world, int seat, int gate, RaceSettings.Mode mode) {
        if (mode == RaceSettings.Mode.DROPPER) return starts.get(gate).above(world).setDirection(new org.bukkit.util.Vector(1, 0, 0));
        if (mode == RaceSettings.Mode.BOAT) {
            Tile tile = gate == 0 ? starts.getFirst() : gates.get(gate - 1).middle();
            var spawn = tile.above(world);
            if (gate == 0) spawn.add(-(seat / 3) * 1.75, 0, (seat % 3 - 1) * 1.65);
            spawn.setYaw(switch (gate) {
                case 1 -> 0;
                case 2 -> 90;
                case 3 -> 180;
                default -> -90;
            });
            return spawn;
        }
        Tile tile = gate == 0 ? starts.getFirst() : gates.get(gate - 1).middle();
        return tile.above(world);
    }

    Location trapperStart(World world) {
        return new Tile(7, FLOOR, 0).above(world);
    }

    boolean dropMiss(Location location, int gate) {
        int x = gate * SHAFT_STRIDE;
        double y = location.getY();
        if (Math.abs(location.getX() - (x + 0.5)) > 4.7 || Math.abs(location.getZ() - 0.5) > 4.7
            || y < DROP_BOTTOM || y > DROP_START + 3) return true;
        if (y >= DROP_START + 0.99) return false;
        // Side and overhead collisions count too. The solid shaft palette uses full cube blocks.
        for (int bx = (int) Math.floor(location.getX() - 0.301); bx <= Math.floor(location.getX() + 0.301); bx++) {
            for (int by = (int) Math.floor(y - 0.01); by <= Math.floor(y + 1.795); by++) {
                for (int bz = (int) Math.floor(location.getZ() - 0.301); bz <= Math.floor(location.getZ() + 0.301); bz++) {
                    if (blocks.getOrDefault(new Tile(bx, by, bz), Material.AIR).isSolid()) return true;
                }
            }
        }
        return false;
    }

    boolean dropLanded(Location location, int gate) {
        // The basin surface is one source block deep, directly above its solid floor.
        return location.getBlockY() == DROP_BOTTOM + 1
            && Math.abs(location.getX() - (gate * SHAFT_STRIDE + 0.5)) <= 4.69
            && Math.abs(location.getZ() - 0.5) <= 4.69;
    }

    boolean offFootCourse(Location location) {
        return location.getY() < FLOOR - 3;
    }

    boolean offBoatTrack(Location location) {
        return location.getY() < FLOOR + 0.5 || location.getY() > FLOOR + 3
            || blocks.get(new Tile(location.getBlockX(), FLOOR, location.getBlockZ())) == null;
    }

    private void dropper(int shafts) {
        for (int index = 0; index < shafts; index++) {
            int x = index * SHAFT_STRIDE;
            starts.add(new Tile(x - 3, DROP_START, 0));
            gates.add(new Gate(x - 4, x + 4, DROP_BOTTOM, -4, 4));
            for (int y = DROP_BOTTOM; y <= DROP_START; y++) {
                rectangle(x - 5, x + 5, y, -5, 5, y % 8 == 0 ? Material.CYAN_TERRACOTTA : Material.DEEPSLATE_TILES);
            }
            fill(x - 4, x + 4, DROP_BOTTOM, -4, 4, Material.PRISMARINE_BRICKS);
            fill(x - 4, x + 4, DROP_BOTTOM + 1, -4, 4, Material.WATER);
            fill(x - 4, x - 2, DROP_START, -2, 2, Material.SMOOTH_QUARTZ);
            int holeX = x + random.nextInt(-1, 2);
            int holeZ = random.nextInt(-1, 2);
            for (int y = DROP_START - 11; y > DROP_BOTTOM + 6; y -= 11) {
                for (int bx = x - 4; bx <= x + 4; bx++) {
                    for (int bz = -4; bz <= 4; bz++) {
                        if (Math.abs(bx - holeX) > 1 || Math.abs(bz - holeZ) > 1) {
                            put(bx, y, bz, Material.ORANGE_TERRACOTTA);
                        }
                    }
                }
                // Keep an overlap wide enough to change direction at the speed of the lower falls.
                if (random.nextBoolean()) holeX = stepHole(holeX, x);
                else holeZ = stepHole(holeZ, 0);
            }
        }
    }

    private int stepHole(int current, int center) {
        int step = random.nextBoolean() ? 1 : -1;
        int next = current + step;
        return Math.abs(next - center) > 2 ? current - step : next;
    }

    private void deathrun(int sections) {
        starts.add(new Tile(0, FLOOR, 0));
        var palette = TrapKind.values();
        int offset = random.nextInt(palette.length);
        for (int i = 0; i < sections; i++) {
            int from = i * 12;
            int z = from + 6;
            var kind = palette[(offset + i) % palette.length];
            fill(-2, 2, FLOOR, from - 2, from + 14, Material.STONE_BRICKS);
            fill(5, 9, FLOOR, from - 2, from + 14, Material.POLISHED_DEEPSLATE);
            for (int wallY = FLOOR + 1; wallY <= FLOOR + 4; wallY++) {
                fill(4, 4, wallY, from - 2, from + 14, Material.GLASS);
            }
            gates.add(new Gate(-2, 2, FLOOR, from + 11, from + 13));
            traps.add(new Trap(kind, new Tile(6, FLOOR + 1, z), z));
        }
        for (int i = 0; i < sections; i++) {
            var trap = traps.get(i);
            int z = trap.z();
            fill(-2, 2, FLOOR, z - 1, z + 1, RaceTraps.floor(trap.kind()));
            fill(-2, 2, FLOOR, i * 12 + 11, i * 12 + 13, Material.LIME_CONCRETE);
            put(5, FLOOR + 1, z, Material.COPPER_BLOCK);
            put(6, FLOOR + 1, z, Material.STONE_BUTTON);
            if (trap.kind() == TrapKind.PISTON) {
                put(-3, FLOOR, z, Material.PISTON);
            }
            if (trap.kind() == TrapKind.LAVA) {
                fill(-2, 2, FLOOR - 1, z - 1, z + 1, Material.OBSIDIAN);
            }
        }
    }

    private void parkour(int sections) {
        starts.add(new Tile(0, FLOOR, 0));
        fill(-2, 2, FLOOR, -2, 2, Material.LIME_CONCRETE);
        int z = 0;
        for (int section = 0; section < sections; section++) {
            int tier = Math.min(2, section * 3 / sections);
            int side = random.nextBoolean() ? 1 : -1;
            Material material = switch (tier) {
                case 0 -> Material.CUT_SANDSTONE;
                case 1 -> Material.WAXED_CUT_COPPER;
                default -> Material.POLISHED_TUFF;
            };
            int x = side;
            for (int jump = 0; jump < 4; jump++) {
                z += 4;
                int width = tier == 2 ? 0 : 1;
                fill(x - width, x + width, FLOOR, z, z + (tier == 2 ? 0 : 1), material);
                if (tier > 0 && jump == 1) {
                    var pad = new Tile(x, FLOOR, z);
                    var target = new Tile(-x, FLOOR + 2, z + 8);
                    windPads.add(new WindPad(pad, target));
                    put(x, FLOOR, z, Material.LIGHT_BLUE_CONCRETE);
                    fill(target.x() - 1, target.x() + 1, target.y(), target.z() - 2, target.z() + 2, material);
                    z += 4;
                    jump++;
                }
                x = -x;
            }
            z += 4;
            fill(-2, 2, FLOOR, z - 1, z + 1, Material.LIME_CONCRETE);
            gates.add(new Gate(-2, 2, FLOOR, z - 1, z + 1));
            if (tier == 2) {
                for (int y = FLOOR; y <= FLOOR + 3; y++) {
                    put(-3, y, z, Material.TUFF_BRICKS);
                    put(3, y, z, Material.TUFF_BRICKS);
                }
                put(-3, FLOOR + 4, z, Material.COPPER_BULB);
                put(3, FLOOR + 4, z, Material.COPPER_BULB);
            }
        }
    }

    private void boat() {
        starts.add(new Tile(-7, FLOOR, 0));
        int iceOffset = random.nextInt(2);
        for (int x = -18; x <= 18; x++) {
            for (int z = -3; z <= 28; z++) {
                if (Math.abs(x) >= 13 || z <= 3 || z >= 22) {
                    boolean rail = Math.abs(x) == 18 || z == -3 || z == 28
                        || (Math.abs(x) == 13 && z > 3 && z < 22) || (z == 3 || z == 22) && Math.abs(x) < 13;
                    put(x, FLOOR, z, (x + z + iceOffset) % 5 == 0 ? Material.BLUE_ICE : Material.PACKED_ICE);
                    if (rail) put(x, FLOOR + 1, z, Material.LIGHT_BLUE_STAINED_GLASS);
                }
            }
        }
        gates.add(new Gate(14, 17, FLOOR, 10, 13));
        gates.add(new Gate(-2, 2, FLOOR, 23, 27));
        gates.add(new Gate(-17, -14, FLOOR, 10, 13));
        gates.add(new Gate(-5, -2, FLOOR, -2, 2));
        for (var gate : gates) {
            for (int x = gate.minX(); x <= gate.maxX(); x++) {
                for (int z = gate.minZ(); z <= gate.maxZ(); z++) put(x, FLOOR, z, Material.BLUE_ICE);
            }
        }
        fill(18, 18, FLOOR + 2, 10, 13, Material.SEA_LANTERN);
        fill(-2, 2, FLOOR + 2, 28, 28, Material.SEA_LANTERN);
        fill(-18, -18, FLOOR + 2, 10, 13, Material.SEA_LANTERN);
        fill(-5, -2, FLOOR + 2, -3, -3, Material.SEA_LANTERN);
        itemBoxes.add(new Gate(6, 7, FLOOR, -2, 2));
        itemBoxes.add(new Gate(14, 17, FLOOR, 16, 17));
        itemBoxes.add(new Gate(6, 7, FLOOR, 23, 27));
        itemBoxes.add(new Gate(-17, -14, FLOOR, 5, 6));
        for (var box : itemBoxes) {
            for (int x = box.minX(); x <= box.maxX(); x++) {
                for (int z = box.minZ(); z <= box.maxZ(); z++) put(x, FLOOR, z, Material.BLUE_ICE);
            }
        }
    }

    private void rectangle(int minX, int maxX, int y, int minZ, int maxZ, Material material) {
        fill(minX, maxX, y, minZ, minZ, material);
        fill(minX, maxX, y, maxZ, maxZ, material);
        fill(minX, minX, y, minZ + 1, maxZ - 1, material);
        fill(maxX, maxX, y, minZ + 1, maxZ - 1, material);
    }

    private void fill(int minX, int maxX, int y, int minZ, int maxZ, Material material) {
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) put(x, y, z, material);
        }
    }

    private void put(int x, int y, int z, Material material) {
        blocks.put(new Tile(x, y, z), material);
    }
}
