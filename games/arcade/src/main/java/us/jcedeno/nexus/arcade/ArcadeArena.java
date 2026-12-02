package us.jcedeno.nexus.arcade;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;
import us.jcedeno.nexus.game.world.ChunkLoadQueue.Position;
import us.jcedeno.nexus.game.world.VoidChunkGenerator;

/** Reuses one preloaded footprint and applies each layout under a block-write budget. */
final class ArcadeArena {
    record Cell(int x, int y, int z) {}

    private final Plugin plugin;
    private final World world;
    private final ChunkLoadQueue<Position> chunks;
    private final int floorY;
    private final int budget;
    private final Map<Cell, Material> blocks = new LinkedHashMap<>();
    private final Map<Cell, Material> pending = new LinkedHashMap<>();
    private final Set<Position> tickets = new HashSet<>();
    private final Set<Entity> entities = new HashSet<>();

    ArcadeArena(Plugin plugin, int floorY, int radius, int budget) {
        this.plugin = plugin;
        this.floorY = floorY;
        this.budget = budget;
        world = new WorldCreator("nexus-arcade").generator(new VoidChunkGenerator()).generateStructures(false)
            .createWorld();
        if (world == null) {
            throw new IllegalStateException("Could not create the Arcade world");
        }
        world.setAutoSave(false);
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.PVP, true);
        world.setGameRule(GameRules.MOB_GRIEFING, false);
        world.setTime(13000);
        var positions = new ArrayList<Position>();
        for (int x = (-radius - 4) >> 4; x <= (radius + 4) >> 4; x++) {
            for (int z = (-radius - 4) >> 4; z <= (radius + 4) >> 4; z++) {
                positions.add(new Position(x, z));
            }
        }
        chunks = new ChunkLoadQueue<>(world, positions, pos -> pos, 4);
    }

    World world() {
        return world;
    }

    int floorY() {
        return floorY;
    }

    Location feet(int x, int z) {
        return new Location(world, x + 0.5, floorY + 1, z + 0.5);
    }

    Location overlook() {
        return feet(0, 0).add(0, 8, 0);
    }

    boolean preload() {
        chunks.request();
        ChunkLoadQueue.Loaded<Position> loaded;
        while ((loaded = chunks.pollReady()) != null) {
            loaded.chunk().addPluginChunkTicket(plugin);
            tickets.add(loaded.job());
        }
        return chunks.exhausted();
    }

    void prepare(Map<Cell, Material> layout) {
        pending.clear();
        blocks.keySet().stream().filter(cell -> !layout.containsKey(cell)).forEach(cell -> pending.put(cell, Material.AIR));
        layout.forEach((cell, material) -> {
            if (blocks.get(cell) != material) {
                pending.put(cell, material);
            }
        });
    }

    boolean build() {
        var next = pending.entrySet().iterator();
        for (int i = 0; i < budget && next.hasNext(); i++) {
            var edit = next.next();
            block(edit.getKey(), edit.getValue());
            next.remove();
        }
        return pending.isEmpty();
    }

    void block(Cell cell, Material material) {
        world.getBlockAt(cell.x(), floorY + cell.y(), cell.z()).setType(material, false);
        if (material.isAir()) {
            blocks.remove(cell);
        } else {
            blocks.put(cell, material);
        }
    }

    <T extends Entity> T spawn(Location location, Class<T> type, Consumer<T> configure) {
        T entity = world.spawn(location, type, spawned -> {
            spawned.setPersistent(false);
            configure.accept(spawned);
        });
        entities.add(entity);
        return entity;
    }

    void track(Entity entity) {
        entity.setPersistent(false);
        entities.add(entity);
    }

    void remove(Entity entity) {
        entity.remove();
        entities.remove(entity);
    }

    void clearEntities() {
        entities.forEach(Entity::remove);
        entities.clear();
    }

    void close() {
        clearEntities();
        for (Cell cell : List.copyOf(blocks.keySet())) {
            block(cell, Material.AIR);
        }
        tickets.forEach(position -> world.removePluginChunkTicket(position.x(), position.z(), plugin));
        tickets.clear();
    }
}
