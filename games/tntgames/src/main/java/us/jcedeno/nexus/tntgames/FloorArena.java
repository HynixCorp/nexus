package us.jcedeno.nexus.tntgames;

import io.papermc.paper.math.Position;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.block.Block;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;
import us.jcedeno.nexus.game.world.VoidChunkGenerator;

/** Budgeted construction and in-place restoration of a layered void arena. */
final class FloorArena {
    record Tile(int x, int y, int z) {}
    private record Column(int x, int z) {}

    private final Plugin plugin;
    private final World world;
    private final TntSettings settings;
    private final TntSettings.Arena layout;
    private final List<Column> starts;
    private final Set<Column> safeColumns = new LinkedHashSet<>();
    private final Set<Tile> broken = new LinkedHashSet<>();
    private final ChunkLoadQueue<ChunkLoadQueue.Position> loading;
    private Iterator<Tile> building = List.<Tile>of().iterator();

    static FloorArena create(Plugin plugin, TntSettings settings, int capacity) {
        var creator = WorldCreator.ofKey(new NamespacedKey(plugin, "arena-" + UUID.randomUUID()))
            .seed(settings.seed()).generator(new VoidChunkGenerator()).generateStructures(false)
            .forcedSpawnPosition(Position.block(0, settings.arena().height() + 13, 0), 0, 0);
        var world = Objects.requireNonNull(plugin.getServer().createWorld(creator), "Could not create TNT Games arena");
        world.setAutoSave(false);
        world.setGameRule(GameRules.PVP, true);
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.ALLOW_ENTERING_NETHER_USING_PORTALS, false);
        world.setGameRule(GameRules.SHOW_DEATH_MESSAGES, false);
        world.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        world.getWorldBorder().setCenter(0.5, 0.5);
        return new FloorArena(plugin, world, settings, capacity);
    }

    FloorArena(Plugin plugin, World world, TntSettings settings, int capacity) {
        this.plugin = plugin;
        this.world = world;
        this.settings = settings;
        layout = settings.arena();
        starts = selectStarts(capacity);
        safeColumns.addAll(starts);
        var chunks = new ArrayList<ChunkLoadQueue.Position>();
        for (int x = -layout.radius() >> 4; x <= layout.radius() >> 4; x++) {
            for (int z = -layout.radius() >> 4; z <= layout.radius() >> 4; z++) {
                chunks.add(new ChunkLoadQueue.Position(x, z));
            }
        }
        loading = new ChunkLoadQueue<>(world, chunks, position -> position, 4);
    }

    World world() {
        return world;
    }

    int voidY() {
        return layout.height() - (layout.layers() - 1) * layout.layerGap() - 8;
    }

    int radius() {
        return layout.radius();
    }

    int nearestLayer(double y) {
        int depth = Math.clamp(Math.round((layout.height() + 1 - y) / layout.layerGap()), 0, layout.layers() - 1);
        return layout.height() - depth * layout.layerGap();
    }

    boolean buildTick() {
        for (int budget = layout.blocksPerTick(); budget > 0; budget--) {
            if (!building.hasNext()) {
                loading.request();
                if (loading.exhausted()) return true;
                var loaded = loading.pollReady();
                if (loaded == null) return false;
                loaded.chunk().addPluginChunkTicket(plugin);
                building = chunkTiles(loaded.job()).iterator();
            }
            Tile tile = building.next();
            block(tile).setType(isFloor(tile) ? material(tile) : Material.TINTED_GLASS, false);
        }
        return false;
    }

    private List<Tile> chunkTiles(ChunkLoadQueue.Position chunk) {
        var tiles = new ArrayList<Tile>();
        int radius = layout.radius();
        int minX = Math.max(-radius, chunk.x() << 4);
        int minZ = Math.max(-radius, chunk.z() << 4);
        int maxX = Math.min(radius, (chunk.x() << 4) + 15);
        int maxZ = Math.min(radius, (chunk.z() << 4) + 15);
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int layer = 0; layer < layout.layers(); layer++) {
                    tiles.add(new Tile(x, layout.height() - layer * layout.layerGap(), z));
                }
                if (Math.abs(x) <= 3 && Math.abs(z) <= 3) tiles.add(new Tile(x, layout.height() + 12, z));
            }
        }
        return tiles;
    }

    boolean isFloor(Tile tile) {
        int depth = layout.height() - tile.y();
        return Math.abs(tile.x()) <= layout.radius() && Math.abs(tile.z()) <= layout.radius()
            && depth >= 0 && depth % layout.layerGap() == 0 && depth / layout.layerGap() < layout.layers();
    }

    boolean intact(Tile tile) {
        return isFloor(tile) && !broken.contains(tile);
    }

    Tile tile(Block block) {
        return new Tile(block.getX(), block.getY(), block.getZ());
    }

    Material material(Tile tile) {
        if (settings.mode() == TntMode.SPLEEF) {
            long hash = settings.seed() ^ (tile.x() * 341873128712L) ^ (tile.y() * 132897987541L) ^ (tile.z() * 42317861L);
            boolean trap = !safeColumns.contains(new Column(tile.x(), tile.z()))
                && new java.util.Random(hash).nextInt(100) < layout.powderSnowPercent();
            return trap ? Material.POWDER_SNOW : Material.SNOW_BLOCK;
        }
        int index = switch (layout.pattern()) {
            case CHECKER -> Math.floorDiv(tile.x(), 2) + Math.floorDiv(tile.z(), 2) + tile.y();
            case RINGS -> Math.max(Math.abs(tile.x()), Math.abs(tile.z())) / 2 + tile.y();
            case MOSAIC -> Math.floorDiv(tile.x() + tile.z(), 3) + Math.floorDiv(tile.z(), 4) + tile.y();
        };
        if (settings.mode() == TntMode.BOW_SPLEEF && (index & 1) == 0) return Material.TNT;
        return layout.palette().get(Math.floorMod(index, layout.palette().size()));
    }

    boolean breakTile(Tile tile) {
        if (!isFloor(tile) || !broken.add(tile)) return false;
        block(tile).setType(Material.AIR, false);
        return true;
    }

    boolean restoreTick() {
        var tiles = broken.iterator();
        for (int budget = layout.blocksPerTick(); tiles.hasNext() && budget > 0; budget--) {
            Tile tile = tiles.next();
            block(tile).setType(material(tile), false);
            tiles.remove();
        }
        return broken.isEmpty();
    }

    List<Tile> contacts(Location at) {
        // Check every tile under the player's footprint so walking seams cannot preserve a floor.
        int y = (int) Math.floor(at.getY() - 0.01);
        if (Math.abs(at.getY() - y - 1) > 0.08) return List.of();
        var tiles = new ArrayList<Tile>(4);
        int west = Location.locToBlock(at.getX() - 0.299);
        int east = Location.locToBlock(at.getX() + 0.299);
        int north = Location.locToBlock(at.getZ() - 0.299);
        int south = Location.locToBlock(at.getZ() + 0.299);
        for (int x = west; x <= east; x++) {
            for (int z = north; z <= south; z++) {
                var tile = new Tile(x, y, z);
                if (intact(tile)) tiles.add(tile);
            }
        }
        return tiles;
    }

    Location start(int slot) {
        var column = starts.get(slot);
        return onFloor(column.x(), layout.height(), column.z());
    }

    Location respawn(int slot, BlockVanishQueue<Tile> pending) {
        var preferred = starts.get(slot);
        for (int depth = 0; depth < layout.layers(); depth++) {
            int y = layout.height() - depth * layout.layerGap();
            var center = new Tile(preferred.x(), y, preferred.z());
            if (safe(center, pending)) return onFloor(center.x(), y, center.z());
            for (int distance = 1; distance <= layout.radius() * 2; distance++) {
                for (int offset = -distance; offset < distance; offset++) {
                    for (var tile : List.of(new Tile(preferred.x() + offset, y, preferred.z() - distance),
                            new Tile(preferred.x() + distance, y, preferred.z() + offset),
                            new Tile(preferred.x() - offset, y, preferred.z() + distance),
                            new Tile(preferred.x() - distance, y, preferred.z() - offset))) {
                        if (safe(tile, pending)) return onFloor(tile.x(), y, tile.z());
                    }
                }
            }
        }
        return null;
    }

    private boolean safe(Tile tile, BlockVanishQueue<Tile> pending) {
        return intact(tile) && !pending.contains(tile);
    }

    Location overlook() {
        return new Location(world, 0.5, layout.height() + 13, 0.5);
    }

    private Location onFloor(int x, int y, int z) {
        float yaw = (float) Math.toDegrees(Math.atan2(x, -z));
        return new Location(world, x + 0.5, y + 1, z + 0.5, yaw, 0);
    }

    private List<Column> selectStarts(int capacity) {
        int edge = layout.radius() - 1;
        var selected = new ArrayList<Column>();
        selected.add(new Column(-edge, 0));
        if (capacity == 1) return selected;
        selected.add(new Column(edge, 0));
        var candidates = new ArrayList<Column>();
        for (int x = -edge; x <= edge; x += 2) {
            for (int z = -edge; z <= edge; z += 2) {
                var tile = new Column(x, z);
                if (!selected.contains(tile)) candidates.add(tile);
            }
        }
        while (selected.size() < capacity) {
            var next = candidates.stream().max(Comparator.comparingInt(candidate -> selected.stream()
                .mapToInt(seat -> distanceSquared(seat, candidate)).min().orElseThrow())).orElseThrow();
            selected.add(next);
            candidates.remove(next);
        }
        return List.copyOf(selected);
    }

    private static int distanceSquared(Column first, Column second) {
        int dx = first.x() - second.x();
        int dz = first.z() - second.z();
        return dx * dx + dz * dz;
    }

    private Block block(Tile tile) {
        return world.getBlockAt(tile.x(), tile.y(), tile.z());
    }

    void close(Location lobby) {
        world.getPlayers().forEach(player -> player.teleport(lobby));
        world.removePluginChunkTickets(plugin);
        Path folder = world.getWorldPath().toAbsolutePath().normalize();
        Path level = plugin.getServer().getLevelDirectory().toAbsolutePath().normalize();
        boolean separate = !level.startsWith(folder) && plugin.getServer().getWorlds().stream()
            .filter(other -> !world.equals(other))
            .noneMatch(other -> other.getWorldPath().toAbsolutePath().normalize().startsWith(folder));
        if (plugin.getServer().unloadWorld(world, false) && separate) {
            Thread.ofVirtual().name("tntgames-world-cleanup").start(() -> delete(folder));
        }
    }

    private void delete(Path folder) {
        try (var paths = Files.walk(folder)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        } catch (IOException error) {
            plugin.getLogger().log(Level.WARNING, "Could not delete TNT Games arena " + folder, error);
        }
    }
}
