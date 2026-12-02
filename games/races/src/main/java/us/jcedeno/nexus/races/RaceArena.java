package us.jcedeno.nexus.races;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.FaceAttachable.AttachedFace;
import org.bukkit.block.data.type.Switch;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;
import us.jcedeno.nexus.game.world.ChunkLoadQueue.Position;
import us.jcedeno.nexus.races.RaceCourse.Tile;

final class RaceArena implements AutoCloseable {
    private final Plugin plugin;
    private final World world;
    private final int budget;
    private final ChunkLoadQueue<Position> loads;
    private final Map<Position, List<Map.Entry<Tile, Material>>> chunks = new LinkedHashMap<>();
    private Iterator<Map.Entry<Tile, Material>> blocks = List.<Map.Entry<Tile, Material>>of().iterator();

    RaceArena(Plugin plugin, World world, RaceCourse course, int budget) {
        this.plugin = plugin;
        this.world = world;
        this.budget = budget;
        course.blocks.entrySet().forEach(entry -> chunks.computeIfAbsent(entry.getKey().chunk(), ignored -> new ArrayList<>()).add(entry));
        loads = new ChunkLoadQueue<>(world, chunks.keySet(), position -> position, 3);
    }

    boolean prepare() {
        loads.request();
        for (int remaining = budget; remaining > 0; remaining--) {
            if (!blocks.hasNext()) {
                var ready = loads.pollReady();
                if (ready == null) return loads.exhausted();
                ready.chunk().addPluginChunkTicket(plugin);
                blocks = chunks.remove(ready.job()).iterator();
            }
            var entry = blocks.next();
            var tile = entry.getKey();
            var block = world.getBlockAt(tile.x(), tile.y(), tile.z());
            switch (entry.getValue()) {
                case STONE_BUTTON -> {
                    var data = (Switch) Material.STONE_BUTTON.createBlockData();
                    data.setAttachedFace(AttachedFace.WALL);
                    data.setFacing(BlockFace.EAST);
                    block.setBlockData(data, false);
                }
                case PISTON -> {
                    var data = (Directional) Material.PISTON.createBlockData();
                    data.setFacing(BlockFace.EAST);
                    block.setBlockData(data, false);
                }
                default -> block.setType(entry.getValue(), false);
            }
        }
        return false;
    }

    @Override public void close() {
        world.removePluginChunkTickets(plugin);
    }
}
