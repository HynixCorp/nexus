package us.jcedeno.nexus.buildbattle;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.logging.Level;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Display;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.buildbattle.PlotBounds.Cell;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;
import us.jcedeno.nexus.game.world.ChunkLoadQueue.Position;
import us.jcedeno.nexus.game.world.WorldReset;

/** Procedural plot grid, asynchronously prepared chunks, and tick-budgeted plot changes. */
final class PlotBoard {
    private static final int MARGIN = 2;
    private static final int GAP = 8;
    private static final int PODIUM_X = -26;
    private static final int PODIUM_Z = 9;
    private static final int LOADS = 4;

    private final Plugin plugin;
    private final BuildSettings.PlotRules rules;
    private final List<PlotBounds> bounds;
    private final WorldReset worlds;
    private final ArrayDeque<Edit> edits = new ArrayDeque<>();
    private World world;
    private ChunkLoadQueue<Position> chunks;
    private boolean ready;

    PlotBoard(Plugin plugin, BuildSettings.PlotRules rules, int capacity) {
        this.plugin = plugin;
        this.rules = rules;
        this.worlds = new WorldReset(plugin);
        int columns = (int) Math.ceil(Math.sqrt(capacity));
        int stride = rules.size() + GAP;
        var grid = new ArrayList<PlotBounds>();
        for (int index = 0; index < capacity; index++) {
            grid.add(new PlotBounds(MARGIN + index % columns * stride, MARGIN + index / columns * stride,
                rules.size(), rules.floorY(), rules.buildHeight()));
        }
        bounds = List.copyOf(grid);
    }

    void prepare() {
        if (ready) return;
        if (world == null) create();
        chunks.request();
        for (var loaded = chunks.pollReady(); loaded != null; loaded = chunks.pollReady()) {
            loaded.chunk().addPluginChunkTicket(plugin);
        }
        ready = chunks.exhausted();
    }

    private void create() {
        world = worlds.create("buildbattle", new Generator());
        world.setAutoSave(false);
        world.setGameRule(GameRules.PVP, false);
        world.setGameRule(GameRules.LOCATOR_BAR, false);
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.RANDOM_TICK_SPEED, 0);
        world.setGameRule(GameRules.FIRE_SPREAD_RADIUS_AROUND_PLAYER, 0);
        world.setGameRule(GameRules.TNT_EXPLODES, false);
        world.setGameRule(GameRules.BLOCK_DROPS, false);
        world.setGameRule(GameRules.ENTITY_DROPS, false);
        world.setGameRule(GameRules.ALLOW_ENTERING_NETHER_USING_PORTALS, false);
        var positions = new LinkedHashSet<Position>();
        include(positions, PODIUM_X - 7, PODIUM_Z - 7, PODIUM_X + 7, PODIUM_Z + 7);
        for (var plot : bounds) {
            include(positions, plot.minX() - 1, plot.minZ() - 1, plot.endX(), plot.endZ());
        }
        chunks = new ChunkLoadQueue<>(world, positions, position -> position, LOADS);
    }

    private static void include(LinkedHashSet<Position> positions, int minX, int minZ, int maxX, int maxZ) {
        for (int x = minX >> 4; x <= maxX >> 4; x++) {
            for (int z = minZ >> 4; z <= maxZ >> 4; z++) positions.add(new Position(x, z));
        }
    }

    World world() { return world; }
    boolean owns(World other) { return world != null && world.equals(other); }
    boolean ready() { return ready; }
    boolean editing() { return !edits.isEmpty(); }

    Plot plot(int index, List<UUID> players) { return new Plot(bounds.get(index), players); }

    Location podiumEntry() { return new Location(world, PODIUM_X + .5, rules.floorY() + 3, PODIUM_Z + 5.5, 180, 15); }

    Location podiumPlace(int place, double memberOffset) {
        int offset = switch (place) {
            case 1 -> 0;
            case 2 -> -3;
            case 3 -> 3;
            default -> throw new IllegalArgumentException("Invalid podium position " + place);
        };
        return new Location(world, PODIUM_X + offset + .5 + memberOffset,
            rules.floorY() + steps(offset) + 1, PODIUM_Z + .5);
    }

    Location podiumLabel(int place) { return podiumPlace(place, 0).add(0, 2.2, 0); }

    boolean onPodium(Location target) {
        return owns(target.getWorld()) && Math.abs(target.getX() - PODIUM_X - .5) < 6.5
            && Math.abs(target.getZ() - PODIUM_Z - .5) < 6.5
            && target.getY() >= rules.floorY() + 1 && target.getY() < rules.floorY() + 10;
    }

    void floor(Plot plot, Material material) {
        plot.busy = true;
        edits.add(new Edit(plot, material, List.<Cell>of().iterator(), false));
    }

    void reset(Plot plot) {
        plot.busy = true;
        plot.decorations.forEach(Display::remove);
        plot.decorations.clear();
        plot.time = Plot.DAY;
        plot.weather = org.bukkit.WeatherType.CLEAR;
        plot.particles = null;
        edits.add(new Edit(plot, Plot.FLOOR, plot.changed.iterator(), true));
    }

    void tickEdits() {
        for (int budget = rules.writesPerTick(); budget > 0 && !edits.isEmpty(); budget--) {
            if (edits.element().write()) edits.remove();
        }
    }

    void dispose() {
        if (world == null || !world.getPlayers().isEmpty()) return;
        try {
            world.removePluginChunkTickets(plugin);
            worlds.delete(world).exceptionally(error -> {
                plugin.getLogger().log(Level.WARNING, "Could not delete the Build Battle arena", error);
                return null;
            });
        } catch (IllegalStateException failure) {
            plugin.getLogger().log(Level.WARNING, "Could not unload the Build Battle arena", failure);
        }
    }

    private final class Edit {
        private final Plot plot;
        private final Material material;
        private final Iterator<Cell> blocks;
        private final boolean reset;
        private int floorCursor;

        Edit(Plot plot, Material material, Iterator<Cell> blocks, boolean reset) {
            this.plot = plot;
            this.material = material;
            this.blocks = blocks;
            this.reset = reset;
        }

        boolean write() {
            if (blocks.hasNext()) {
                var cell = blocks.next();
                world.getBlockAt(cell.x(), cell.y(), cell.z()).setType(Material.AIR, false);
                blocks.remove();
                return false;
            }
            var area = plot.bounds;
            if (material != plot.floor && floorCursor < area.size() * area.size()) {
                world.getBlockAt(area.minX() + floorCursor / area.size(), area.floorY(),
                    area.minZ() + floorCursor % area.size()).setType(material, false);
                floorCursor++;
                return false;
            }
            plot.floor = material;
            if (reset) {
                plot.redstone.clear();
                plot.fluids.clear();
            }
            plot.busy = false;
            return true;
        }
    }

    private static int steps(int offset) { return offset == 0 ? 3 : offset < 0 ? 2 : 1; }

    private final class Generator extends ChunkGenerator {
        @Override
        public Location getFixedSpawnLocation(World generated, Random random) {
            return new Location(generated, PODIUM_X + .5, rules.floorY() + 1, PODIUM_Z + 5.5);
        }

        @Override
        public void generateSurface(WorldInfo info, Random random, int chunkX, int chunkZ, ChunkData chunk) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) surface(chunk, x, z, chunkX * 16 + x, chunkZ * 16 + z);
            }
        }

        private void surface(ChunkData chunk, int x, int z, int worldX, int worldZ) {
            int y = rules.floorY();
            for (var plot : bounds) {
                if (plot.inside(worldX, worldZ)) {
                    chunk.setBlock(x, y, z, Plot.FLOOR);
                    return;
                }
                if (worldX >= plot.minX() - 1 && worldX <= plot.endX()
                    && worldZ >= plot.minZ() - 1 && worldZ <= plot.endZ()) {
                    chunk.setBlock(x, y, z, Material.CYAN_CONCRETE);
                    chunk.setRegion(x, y + 1, z, x + 1, plot.topY() + 3, z + 1, Material.CYAN_TERRACOTTA);
                    chunk.setBlock(x, plot.topY() + 3, z, Material.CYAN_STAINED_GLASS);
                    return;
                }
            }
            int dx = worldX - PODIUM_X;
            int dz = worldZ - PODIUM_Z;
            if (Math.abs(dx) > 6 || Math.abs(dz) > 6) return;
            chunk.setBlock(x, y, z, Material.POLISHED_DEEPSLATE);
            if (Math.abs(dz) > 1 || Math.abs(dx) > 4) return;
            int offset = dx < -1 ? -3 : dx > 1 ? 3 : 0;
            var tile = offset == 0 ? Material.GOLD_BLOCK : offset < 0 ? Material.IRON_BLOCK : Material.COPPER_BLOCK;
            for (int step = 1; step <= steps(offset); step++) chunk.setBlock(x, y + step, z, tile);
        }
    }
}
