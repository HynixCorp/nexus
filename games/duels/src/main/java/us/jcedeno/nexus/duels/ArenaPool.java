package us.jcedeno.nexus.duels;

import java.util.*;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;
import us.jcedeno.nexus.game.world.ChunkLoadQueue.Position;

/** Owns the reserved regions, temporary block changes and incremental build/reset queues. */
final class ArenaPool implements AutoCloseable {
    static final int FLOOR = 96;
    private static final int RADIUS = 13;
    private static final int STRIDE = 384;
    private static final int HEIGHT = 28;
    private static final int COLUMNS = 8;

    enum Shape { COURT, SUMO, BRIDGE, CRYSTAL }
    private record Cell(int x, int y, int z) {
        static Cell of(Block block) { return new Cell(block.getX(), block.getY(), block.getZ()); }
    }
    private record Paste(Cell cell, Material material) {}
    private final World world;
    private final Plugin plugin;
    private final int budget;
    private final List<Arena> arenas = new ArrayList<>();
    private final ArrayDeque<Arena> free = new ArrayDeque<>();
    private final ArrayDeque<Arena> work = new ArrayDeque<>();

    ArenaPool(Plugin plugin, World world, DuelRules rules) {
        this.world = world;
        this.plugin = plugin;
        budget = rules.blockBudget();
        for (int i = 0; i < rules.arenas(); i++) {
            var arena = new Arena(i, rules.styles().get(i % rules.styles().size()));
            arenas.add(arena);
            free.add(arena);
        }
    }

    Arena reserve(DuelRules.Kit kit) {
        Arena arena = free.pollFirst();
        if (arena == null) return null;
        arena.reserved = true;
        arena.prepare(shape(kit));
        return arena;
    }

    int available() { return free.size(); }

    Arena at(Location location) {
        if (!world.equals(location.getWorld())) return null;
        int x = Math.floorDiv(location.getBlockX(), STRIDE);
        int z = Math.floorDiv(location.getBlockZ(), STRIDE) - 1;
        int index = z * COLUMNS + x;
        if (x < 0 || x >= COLUMNS || z < 0 || index >= arenas.size()) return null;
        Arena arena = arenas.get(index);
        return arena.reserved && arena.contains(location) ? arena : null;
    }

    void tick() {
        int remaining = budget;
        for (int count = work.size(); count > 0 && remaining > 0; count--) {
            var arena = work.removeFirst();
            try {
                if (arena.unfinished()) remaining -= arena.advance(Math.min(remaining, 256));
                if (arena.unfinished()) work.addLast(arena);
            } catch (RuntimeException failure) {
                plugin.getLogger().log(java.util.logging.Level.SEVERE, "Failed to prepare Duels arena " + arena.index, failure);
                arena.failed = true;
                arena.release();
            }
        }
    }

    @Override public void close() {
        for (Arena arena : arenas) {
            arena.purgeEntities();
            arena.original.forEach((cell, data) -> arena.block(cell).setBlockData(data, false));
            arena.unpin();
        }
    }

    private static Shape shape(DuelRules.Kit kit) {
        if (kit.objective() == DuelRules.Objective.RING_OUT) return Shape.SUMO;
        if (kit.bridge()) return Shape.BRIDGE;
        return kit.crystals() ? Shape.CRYSTAL : Shape.COURT;
    }

    final class Arena {
        private final int index;
        private final int x;
        private final int z;
        private final DuelRules.Style style;
        private final Map<Cell, BlockData> original = new LinkedHashMap<>();
        private final Set<Cell> placed = new HashSet<>();
        private final Set<Entity> entities = new HashSet<>();
        private final List<Position> pinned = new ArrayList<>(4);
        private ChunkLoadQueue<Position> chunks;
        private Iterator<Paste> paste = Collections.emptyIterator();
        private Shape shape;
        private boolean reserved;
        private boolean resetting;
        private boolean releasing;
        private boolean failed;

        private Arena(int index, DuelRules.Style style) {
            this.index = index;
            this.style = style;
            x = index % COLUMNS * STRIDE + 16;
            z = (1 + index / COLUMNS) * STRIDE + 16;
        }

        private void prepare(Shape next) {
            failed = false;
            var positions = new ArrayList<Position>(4);
            for (int cx = (x - RADIUS) >> 4; cx <= (x + RADIUS) >> 4; cx++) {
                for (int cz = (z - RADIUS) >> 4; cz <= (z + RADIUS) >> 4; cz++) positions.add(new Position(cx, cz));
            }
            chunks = new ChunkLoadQueue<>(world, positions, position -> position, 1);
            if (shape != next) paste = design(next).iterator();
            shape = next;
            work.addLast(this);
        }

        private List<Paste> design(Shape next) {
            var result = new ArrayList<Paste>();
            for (int dx = -RADIUS; dx <= RADIUS; dx++) {
                for (int dz = -RADIUS; dz <= RADIUS; dz++) {
                    boolean edge = Math.abs(dx) == RADIUS || Math.abs(dz) == RADIUS;
                    boolean floor = switch (next) {
                        case SUMO -> dx * dx + dz * dz <= 49;
                        case BRIDGE -> Math.abs(dx) >= 4;
                        default -> true;
                    };
                    Material top = (dx == 0 || dz == 0 || edge) ? style.accent() : style.floor();
                    if (next == Shape.CRYSTAL && (Math.abs(dx) + Math.abs(dz)) % 6 == 0) top = Material.OBSIDIAN;
                    result.add(new Paste(new Cell(x + dx, FLOOR, z + dz), floor ? top : Material.AIR));
                    if (edge) for (int dy = 1; dy <= 3; dy++) {
                        var wall = floor && next != Shape.SUMO && (next != Shape.BRIDGE || Math.abs(dx) >= 4);
                        result.add(new Paste(new Cell(x + dx, FLOOR + dy, z + dz), wall ? style.wall() : Material.AIR));
                    }
                }
            }
            return result;
        }

        private boolean unfinished() { return chunks != null || paste.hasNext() || resetting; }

        private int advance(int budget) {
            if (chunks != null) {
                chunks.request();
                var loaded = chunks.pollReady();
                if (loaded != null) {
                    var pos = loaded.job();
                    loaded.chunk().addPluginChunkTicket(plugin);
                    pinned.add(pos);
                }
                if (!chunks.exhausted()) return 0;
                chunks = null;
            }
            int writes = 0;
            while (writes < budget && paste.hasNext()) {
                var next = paste.next();
                block(next.cell()).setType(next.material(), false);
                writes++;
            }
            if (resetting && !paste.hasNext()) {
                var changes = original.entrySet().iterator();
                while (writes < budget && changes.hasNext()) {
                    var changed = changes.next();
                    block(changed.getKey()).setBlockData(changed.getValue(), false);
                    changes.remove();
                    writes++;
                }
                if (original.isEmpty()) {
                    placed.clear();
                    resetting = false;
                    if (releasing) free();
                }
            }
            return writes;
        }

        private Block block(Cell cell) { return world.getBlockAt(cell.x(), cell.y(), cell.z()); }

        boolean ready() { return !failed && !unfinished(); }
        boolean failed() { return failed; }

        boolean contains(Location at) {
            return world.equals(at.getWorld()) && Math.abs(at.getBlockX() - x) <= RADIUS
                && Math.abs(at.getBlockZ() - z) <= RADIUS && at.getY() >= FLOOR - 12 && at.getY() < FLOOR + HEIGHT;
        }

        boolean buildable(Block block) {
            return contains(block.getLocation()) && Math.abs(block.getX() - x) < RADIUS
                && Math.abs(block.getZ() - z) < RADIUS && (shape == Shape.BRIDGE || block.getY() > FLOOR);
        }

        boolean belowFloor(Location at) { return at.getY() < FLOOR - (shape == Shape.BRIDGE ? 8 : 3); }

        void remember(Block block, BlockData before) { original.computeIfAbsent(Cell.of(block), ignored -> before.clone()); }
        void place(Block block, BlockData before) {
            remember(block, before);
            placed.add(Cell.of(block));
        }
        boolean placed(Block block) { return placed.contains(Cell.of(block)); }
        void broken(Block block) { placed.remove(Cell.of(block)); }

        Location spawn(int team, int member, int teamSize) {
            int dx = switch (shape) {
                case SUMO -> 4;
                case BRIDGE -> 9;
                default -> 8;
            };
            return new Location(world, x + 0.5 + (team == 0 ? -dx : dx), FLOOR + 1,
                z + 0.5 + (teamSize == 1 ? 0 : member * 4 - 2), team == 0 ? -90 : 90, 0);
        }

        Location gallery() { return new Location(world, x + 0.5, FLOOR + 9, z + 0.5, 0, 65); }

        void track(Entity entity) { entities.add(entity); }

        void containEntities() {
            entities.removeIf(entity -> {
                if (!entity.isValid()) return true;
                if (contains(entity.getLocation())) return false;
                entity.remove();
                return true;
            });
        }

        void purgeEntities() {
            entities.forEach(Entity::remove);
            entities.clear();
        }

        void reset() {
            purgeEntities();
            if (!unfinished()) work.addLast(this);
            resetting = true;
        }

        void release() {
            if (!reserved) return;
            if (failed) {
                // Quarantine a failed region; another arena can still host arrivals.
                reserved = false;
                purgeEntities();
                unpin();
                chunks = null;
                paste = Collections.emptyIterator();
                resetting = false;
                return;
            }
            releasing = true;
            reset();
        }

        private void free() {
            unpin();
            reserved = false;
            releasing = false;
            free.addLast(this);
        }

        private void unpin() {
            pinned.forEach(pos -> world.removePluginChunkTicket(pos.x(), pos.z(), plugin));
            pinned.clear();
        }
    }
}
