package us.jcedeno.nexus.bots;

import io.netty.buffer.Unpooled;
import java.util.*;
import org.cloudburstmc.math.vector.Vector3d;
import org.cloudburstmc.math.vector.Vector3i;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftTypes;
import org.geysermc.mcprotocollib.protocol.data.game.chunk.ChunkSection;
import org.geysermc.mcprotocollib.protocol.data.game.level.block.BlockChangeEntry;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundLevelChunkWithLightPacket;

/** Loaded collision columns for the fixture worlds. All wire IDs come from vanilla 26.3 data reports. */
final class Terrain {
    private final Map<Long, List<ChunkSection>> chunks = new HashMap<>();
    private static final int[][] CARDINAL = {{0,1}, {1,0}, {0,-1}, {-1,0}};
    private int minY = -64;

    private static long key(int x, int z) { return ((long) x << 32) | Integer.toUnsignedLong(z); }

    void dimension(int bottom) { chunks.clear(); minY = bottom; }

    void load(ClientboundLevelChunkWithLightPacket packet) {
        var sections = new ArrayList<ChunkSection>();
        var buffer = Unpooled.wrappedBuffer(packet.getChunkData());
        try {
            while (buffer.isReadable()) sections.add(MinecraftTypes.readChunkSection(buffer, 35723, 128));
        } finally {
            buffer.release();
        }
        chunks.put(key(packet.getX(), packet.getZ()), sections);
    }

    void forget(int x, int z) { chunks.remove(key(x, z)); }

    private ChunkSection section(Vector3i p) {
        var column = chunks.get(key(p.getX() >> 4, p.getZ() >> 4));
        int index = (p.getY() - minY) >> 4;
        return column == null || index < 0 || index >= column.size() ? null : column.get(index);
    }

    void change(BlockChangeEntry entry) {
        var p = entry.getPosition();
        var s = section(p);
        if (s != null) s.setBlock(p.getX() & 15, p.getY() & 15, p.getZ() & 15, entry.getBlock());
    }

    int block(Vector3i p) {
        var s = section(p);
        return s == null ? -1 : s.getBlock(p.getX() & 15, p.getY() & 15, p.getZ() & 15);
    }

    /** Whether a body can occupy this cell (air and the few passable blocks the fixtures use). */
    boolean clear(Vector3i p) {
        return switch (block(p)) {
            case 0, 18649, 18650, 2363, 2364, 14770, 14771, 14772, 14773, 3813, 3816 -> true;
            default -> false;
        };
    }

    boolean stand(Vector3i p) {
        var ground = p.add(0,-1,0);
        int state = block(ground);
        return state >= 0 && (state < 89 || state > 120) && !clear(ground) && clear(p) && clear(p.add(0,1,0));
    }

    /** First waypoint on a bounded best-first walk, with head clearance and at most a two-block drop. */
    Vector3i waypoint(Vector3i start, Vector3i goal, Set<Vector3i> blocked) {
        record Node(Vector3i pos, Vector3i first, int cost, int score) {}
        var queue = new PriorityQueue<Node>(Comparator.comparingInt(Node::score));
        var visited = new HashSet<Vector3i>();
        queue.add(new Node(start, start, 0, 0));
        var closest = start;
        int best = start.distanceSquared(goal);
        while (!queue.isEmpty() && visited.size() < 1024) {
            var n = queue.remove();
            if (!visited.add(n.pos)) continue;
            int distance = n.pos.distanceSquared(goal);
            if (distance < best) { best = distance; closest = n.first; }
            if (distance <= 1 && n.cost > 0) return n.first;
            for (var dir : CARDINAL) {
                var next = n.pos.add(dir[0], 0, dir[1]);
                for (int dy : new int[]{0, 1, -1, -2}) {
                    var p = next.add(0,dy,0);
                    if (!stand(p) || dy > 0 && !clear(n.pos.add(0,2,0))
                        || dy < 0 && !clear(next.add(0,1,0))) continue;
                    if (!visited.contains(p) && !blocked.contains(p)) {
                        int cost = n.cost + 1;
                        int estimate = Math.abs(p.getX()-goal.getX()) + Math.abs(p.getZ()-goal.getZ());
                        queue.add(new Node(p, n.cost == 0 ? p : n.first, cost, cost + estimate));
                    }
                    break;
                }
            }
        }
        return closest;
    }

    /** The nearest chest within {@code radius} blocks of the eyes of a player standing at {@code pos}. */
    Vector3i chest(Vector3d pos, int radius) {
        var base = pos.toInt();
        Vector3i closest = null;
        double distance = radius * radius;
        for (int x = -radius; x <= radius; x++) for (int z = -radius; z <= radius; z++) for (int y = -radius; y <= radius; y++) {
            var p = base.add(x,y,z);
            int state = block(p);
            double d = p.toDouble().add(.5,.5,.5).distanceSquared(pos.add(0,1.62,0));
            if (state >= 5543 && state <= 5566 && d < distance) { closest = p; distance = d; }
        }
        return closest;
    }
}
