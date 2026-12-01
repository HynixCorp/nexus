package us.jcedeno.nexus.game.world;

import java.util.ArrayList;
import java.util.List;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

/** One chunk per arena. Preload one chunk at a time and bound block inspections as well as writes. */
public final class DuelRings implements AutoCloseable {
    private static final int WIDTH = 16;
    private static final int HEIGHT = 10;
    private final World world;
    private final Plugin plugin;
    private final int count;
    private final int columns;
    private final int y;
    private final int budget;
    private int ring;
    private int cursor;
    private final ChunkLoadQueue<ChunkLoadQueue.Position> loading;
    private final List<ChunkLoadQueue.Position> tickets = new ArrayList<>();
    private Chunk current;
    private boolean closed;

    /** Builds one ring per possible pairing in the server’s primary world. */
    public DuelRings(Plugin plugin, int maxPlayers, int blocksPerTick) {
        this(plugin, plugin.getServer().getWorlds().getFirst(), maxPlayers / 2, blocksPerTick);
    }

    /** Builds the given number of rings in an explicit world, with one ring per chunk. */
    public DuelRings(Plugin plugin, World world, int count, int blocksPerTick) {
        if (count < 1 || blocksPerTick < 1) throw new IllegalArgumentException("Expected positive ring count and block budget");
        this.plugin = plugin;
        this.world = world;
        this.count = count;
        columns = (int) Math.ceil(Math.sqrt(count));
        y = world.getMaxHeight() - HEIGHT - 2;
        budget = blocksPerTick;
        var positions = new ArrayList<ChunkLoadQueue.Position>(count);
        for (int index = 0; index < count; index++) positions.add(new ChunkLoadQueue.Position(index % columns, index / columns));
        loading = new ChunkLoadQueue<>(world, positions, position -> position, 1);
    }

    /** Returns true when every ring can admit players. */
    public boolean ready() { return ring == count; }

    /** Advances the build once on the server thread. */
    public void tick() {
        if (closed || ready()) return;
        if (current == null) {
            var loaded = loading.pollReady();
            if (loaded == null) {
                loading.request();
                return;
            }
            current = loaded.chunk();
            if (current.addPluginChunkTicket(plugin)) tickets.add(loaded.job());
        }
        int end = Math.min(WIDTH * WIDTH * HEIGHT, cursor + budget);
        for (; cursor < end; cursor++) {
            int x = cursor % WIDTH;
            int z = cursor / WIDTH % WIDTH;
            int h = cursor / (WIDTH * WIDTH);
            var material = block(x, z, h);
            var block = current.getBlock(x, y + h, z);
            if (block.getType() != material) block.setType(material, false);
        }
        if (cursor == WIDTH * WIDTH * HEIGHT) {
            current = null;
            cursor = 0;
            ring++;
        }
    }

    private Material block(int x, int z, int h) {
        int edge = Math.min(Math.min(x, 15 - x), Math.min(z, 15 - z));
        if (h == 0) return (x + z) % 2 == 0 ? Material.POLISHED_ANDESITE : Material.SMOOTH_STONE;
        if (edge <= 2 && h <= 4) return h == 4 ? Material.SMOOTH_QUARTZ : Material.STONE_BRICKS;
        if (edge == 0 && h == 5) return Material.GLASS;
        if (edge == 2 && h == 5) return Material.GLASS_PANE;
        if (x == 1 && z == 3 && h == 5) return Material.ANVIL;
        if (x == 14 && z == 12 && h == 5) return Material.SEA_LANTERN;
        return Material.AIR;
    }

    /** Returns a gallery spawn for a ring. */
    public Location stand(int index) { return at(index, 1.5, 5, 8.5, -90); }

    /** Returns the left or right fighter spawn for a ring. */
    public Location corner(int index, boolean left) {
        return at(index, left ? 4.5 : 11.5, 1, 8.5, left ? -90 : 90);
    }

    /** Tests whether a location is in the given ring’s fighting area. */
    public boolean inPit(Location location, int index) {
        int dx = location.getBlockX() - (index % columns) * WIDTH;
        int dz = location.getBlockZ() - (index / columns) * WIDTH;
        return location.getWorld() == world && dx >= 3 && dx <= 12 && dz >= 3 && dz <= 12
            && location.getY() >= y + 1 && location.getY() < y + 5;
    }

    /** Tests whether a location is in any ring’s gallery. */
    public boolean inStand(Location location) {
        if (location.getWorld() != world || location.getBlockY() < y + 5 || location.getY() > y + 8) return false;
        int x = location.getBlockX(), z = location.getBlockZ();
        if (x < 0 || z < 0 || x / WIDTH >= columns || z / WIDTH * columns + x / WIDTH >= count) return false;
        int dx = x % WIDTH, dz = z % WIDTH;
        return Math.min(Math.min(dx, 15 - dx), Math.min(dz, 15 - dz)) <= 2;
    }

    private Location at(int index, double dx, int dy, double dz, float yaw) {
        return new Location(world, index % columns * WIDTH + dx, y + dy, index / columns * WIDTH + dz, yaw, 0);
    }

    /** Releases the chunk tickets owned by these rings. */
    @Override public void close() {
        closed = true;
        for (var position : tickets) world.removePluginChunkTicket(position.x(), position.z(), plugin);
        tickets.clear();
        current = null;
    }
}
