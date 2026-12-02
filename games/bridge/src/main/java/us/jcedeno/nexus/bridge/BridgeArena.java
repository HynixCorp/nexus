package us.jcedeno.nexus.bridge;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;
import us.jcedeno.nexus.game.world.ChunkLoadQueue.Position;

final class BridgeArena {
    private record Cell(int x, int y, int z) {
        Block block(World world) {
            return world.getBlockAt(x, y, z);
        }

        static Cell of(Block block) {
            return new Cell(block.getX(), block.getY(), block.getZ());
        }
    }

    private record Tile(Cell cell, Material material) {}

    private final Plugin plugin;
    private final World world;
    private final BridgeSettings.Arena settings;
    private final ChunkLoadQueue<Map.Entry<Position, List<Tile>>> chunks;
    private final List<Position> tickets = new ArrayList<>();
    private final Map<Side, List<Cell>> cages = new EnumMap<>(Side.class);
    private final Map<Cell, BlockData> placed = new LinkedHashMap<>();
    private Iterator<Tile> construction = List.<Tile>of().iterator();

    BridgeArena(Plugin plugin, World world, BridgeSettings.Arena settings, boolean rain) {
        this.plugin = plugin;
        this.world = world;
        this.settings = settings;
        world.setAutoSave(false);
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.SPAWN_PHANTOMS, false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.NATURAL_HEALTH_REGENERATION, false);
        world.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        world.setGameRule(GameRules.SHOW_DEATH_MESSAGES, false);
        world.setGameRule(GameRules.ALLOW_ENTERING_NETHER_USING_PORTALS, false);
        world.setTime(6000);
        world.setStorm(rain);
        world.setThundering(false);
        for (Side side : Side.values()) cages.put(side, cageCells(side));
        chunks = new ChunkLoadQueue<>(world, plan(rain).entrySet(), Map.Entry::getKey, 4);
    }

    World world() {
        return world;
    }

    Location spawn(Side side, int seat, int rosterSize) {
        double z = 0.5 + 0.75 * (seat - (rosterSize - 1) / 2.0);
        return new Location(world, spawnX(side) + 0.5, settings.y() + 1, z, 90 * side.direction, 0);
    }

    Location spectator() {
        return new Location(world, 0.5, settings.y() + settings.buildHeight() + 8, 0.5, 0, 60);
    }

    Location goal(Side side) {
        return new Location(world, goalX(side) + 0.5, settings.y() - 1, 0.5);
    }

    Side goalAt(Location location) {
        if (!world.equals(location.getWorld()) || location.getBlockY() >= settings.y()
                || location.getBlockY() < settings.y() - settings.goalDepth()) return null;
        for (Side side : Side.values()) {
            if (goalColumn(side, location.getBlockX(), location.getBlockZ())) return side;
        }
        return null;
    }

    boolean fallen(Location location) {
        return world.equals(location.getWorld()) && location.getY() <= settings.y() - settings.voidDepth();
    }

    boolean canBuild(Block block) {
        if (!world.equals(block.getWorld()) || Math.abs(block.getX()) > settings.distance() + settings.length()
                || Math.abs(block.getZ()) > settings.buildWidth() || block.getY() < settings.y()
                || block.getY() > settings.y() + settings.buildHeight()) return false;
        for (Side side : Side.values()) {
            if (goalColumn(side, block.getX(), block.getZ())
                || (Math.abs(block.getX() - spawnX(side)) <= settings.cageLength()
                    && Math.abs(block.getZ()) <= settings.cageWidth())) return false;
        }
        return true;
    }

    void placed(Block block, BlockData previous) {
        placed.put(Cell.of(block), previous);
    }

    boolean placedByPlayer(Block block) {
        return placed.containsKey(Cell.of(block));
    }

    void broken(Block block) {
        placed.remove(Cell.of(block));
    }

    boolean resetBlocks() {
        var iterator = placed.entrySet().iterator();
        for (int budget = settings.budget(); budget > 0 && iterator.hasNext(); budget--) {
            var entry = iterator.next();
            entry.getKey().block(world).setBlockData(entry.getValue(), false);
            iterator.remove();
        }
        return placed.isEmpty();
    }

    void cage(Side side, BlockData data) {
        for (Cell cell : cages.get(side)) cell.block(world).setBlockData(data, false);
    }

    void openCages() {
        var air = Material.AIR.createBlockData();
        for (Side side : Side.values()) cage(side, air);
    }

    boolean prepare() {
        chunks.request();
        for (int budget = settings.budget(); budget > 0; budget--) {
            while (!construction.hasNext()) {
                var loaded = chunks.pollReady();
                if (loaded == null) return chunks.exhausted();
                if (loaded.chunk().addPluginChunkTicket(plugin)) tickets.add(loaded.job().getKey());
                construction = loaded.job().getValue().iterator();
            }
            var tile = construction.next();
            tile.cell().block(world).setType(tile.material(), false);
        }
        return false;
    }

    void close() {
        for (Position ticket : tickets) world.removePluginChunkTicket(ticket.x(), ticket.z(), plugin);
        tickets.clear();
    }

    private int spawnX(Side side) {
        return side.direction * (settings.distance() - settings.spawnOffset());
    }

    private int goalX(Side side) {
        return side.direction * (settings.distance() + settings.goalOffset());
    }

    private boolean goalColumn(Side side, int x, int z) {
        return Math.abs(x - goalX(side)) <= settings.goalRadius() && Math.abs(z) <= settings.goalRadius();
    }

    private List<Cell> cageCells(Side side) {
        var cells = new ArrayList<Cell>();
        int roof = settings.y() + settings.cageHeight();
        for (int dx = -settings.cageLength(); dx <= settings.cageLength(); dx++) {
            for (int z = -settings.cageWidth(); z <= settings.cageWidth(); z++) {
                for (int y = settings.y() + 1; y <= roof; y++) {
                    if (Math.abs(dx) == settings.cageLength() || Math.abs(z) == settings.cageWidth() || y == roof) {
                        cells.add(new Cell(spawnX(side) + dx, y, z));
                    }
                }
            }
        }
        return List.copyOf(cells);
    }

    private Map<Position, List<Tile>> plan(boolean water) {
        var plan = new LinkedHashMap<Position, List<Tile>>();
        int reach = settings.distance() + settings.length();
        int width = Math.max(settings.width(), settings.buildWidth());
        for (int x = -reach; x <= reach; x++) {
            for (int z = -width; z <= width; z++) {
                var position = new Position(x >> 4, z >> 4);
                var tiles = plan.computeIfAbsent(position, ignored -> new ArrayList<>());
                column(tiles, x, z, water);
            }
        }
        return plan;
    }

    private void column(List<Tile> tiles, int x, int z, boolean water) {
        int distance = Math.abs(x);
        int width = Math.abs(z);
        int y = settings.y();
        if (distance >= settings.distance() - settings.length()) {
            if (width > settings.width()) return;
            Side side = x < 0 ? Side.RED : Side.BLUE;
            if (goalColumn(side, x, z)) {
                tiles.add(new Tile(new Cell(x, y - settings.goalDepth() - 1, z), side.floor));
                return;
            }
            boolean rim = Math.abs(x - goalX(side)) <= settings.goalRadius() + 1 && width <= settings.goalRadius() + 1;
            tiles.add(new Tile(new Cell(x, y, z), rim ? side.blocks : side.floor));
            int depth = rim ? Math.max(settings.depth(), settings.goalDepth()) : settings.depth();
            for (int layer = 1; layer < depth; layer++) {
                tiles.add(new Tile(new Cell(x, y - layer, z), Material.DEEPSLATE));
            }
        } else if (water && width == settings.laneWidth() + 1) {
            tiles.add(new Tile(new Cell(x, y - 1, z), Material.POLISHED_ANDESITE));
            tiles.add(new Tile(new Cell(x, y, z), Material.WATER));
        } else if (width <= settings.laneWidth() || (distance <= settings.midLength() && width <= settings.midWidth())
                || (water && width == settings.laneWidth() + 2)) {
            tiles.add(new Tile(new Cell(x, y, z), Material.POLISHED_ANDESITE));
        }
    }
}
