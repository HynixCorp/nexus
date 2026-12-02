package us.jcedeno.nexus.murdermystery;

import io.papermc.paper.math.Position;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.type.Door;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;
import us.jcedeno.nexus.game.world.VoidChunkGenerator;

/** Generates a disposable mansion over a void with asynchronous chunk loads and a block budget. */
final class MansionArena {
    private final JavaPlugin plugin;
    private final MatchSettings.Mansion settings;
    private final CompletableFuture<MansionPlan> planning = new CompletableFuture<>();
    private MansionPlan plan;
    private World world;
    private ChunkLoadQueue<MansionPlan.Batch> queue;
    private ChunkLoadQueue.Loaded<MansionPlan.Batch> current;
    private int cursor;
    private boolean ready;

    MansionArena(JavaPlugin plugin, MatchSettings.Mansion settings) {
        this.plugin = plugin;
        this.settings = settings;
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                planning.complete(new MansionPlan(settings));
            } catch (RuntimeException failure) {
                planning.completeExceptionally(failure);
            }
        });
    }

    void buildTick() {
        if (ready || !planning.isDone()) {
            return;
        }
        if (world == null) {
            plan = planning.resultNow();
            world = createWorld();
            queue = new ChunkLoadQueue<>(world, plan.batches, MansionPlan.Batch::chunk, 4);
        }
        for (int budget = settings.blocksPerTick(); budget > 0;) {
            if (current == null) {
                queue.request();
                if (queue.exhausted()) {
                    ready = true;
                    plugin.getLogger().info("Murder Mystery mansion ready with " + plan.spawns.size()
                        + " spawn positions and " + plan.gold.size() + " gold positions");
                    return;
                }
                current = queue.pollReady();
                if (current == null) {
                    return;
                }
                current.chunk().addPluginChunkTicket(plugin);
            }
            var blocks = current.job().blocks();
            int end = Math.min(blocks.size(), cursor + budget);
            budget -= end - cursor;
            while (cursor < end) {
                place(blocks.get(cursor++));
            }
            if (cursor == blocks.size()) {
                current = null;
                cursor = 0;
            }
        }
    }

    private World createWorld() {
        var key = new NamespacedKey(plugin, "mansion-" + UUID.randomUUID());
        var origin = plan.entrance;
        var creator = WorldCreator.ofKey(key).generator(new VoidChunkGenerator()).generateStructures(false)
            .forcedSpawnPosition(Position.block(origin.x(), origin.y(), origin.z()), 0, 0);
        World arena = plugin.getServer().createWorld(creator);
        if (arena == null) {
            throw new IllegalStateException("Could not create the Murder Mystery world");
        }
        arena.setAutoSave(false);
        arena.setGameRule(GameRules.PVP, true);
        arena.setGameRule(GameRules.SPAWN_MOBS, false);
        arena.setGameRule(GameRules.ADVANCE_TIME, false);
        arena.setGameRule(GameRules.ADVANCE_WEATHER, false);
        arena.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        arena.setGameRule(GameRules.SHOW_DEATH_MESSAGES, false);
        arena.setGameRule(GameRules.ALLOW_ENTERING_NETHER_USING_PORTALS, false);
        arena.getWorldBorder().setCenter(0.5, 0.5);
        arena.getWorldBorder().setSize(plan.radius * 2);
        return arena;
    }

    private void place(MansionPlan.Block placement) {
        var point = placement.point();
        var block = world.getBlockAt(point.x(), point.y(), point.z());
        if (placement.doorFacing() == null) {
            block.setType(placement.material(), false);
            return;
        }
        var door = (Door) placement.material().createBlockData();
        door.setFacing(placement.doorFacing());
        door.setHalf(placement.upperDoor() ? Bisected.Half.TOP : Bisected.Half.BOTTOM);
        block.setBlockData(door, false);
    }

    boolean ready() { return ready; }
    boolean contains(World other) { return world != null && world.equals(other); }
    boolean belowFloor(Location location) { return location.getY() < settings.height() - 2; }
    Location entrance() { return location(plan.entrance); }
    List<Location> spawns() { return plan.spawns.stream().map(this::location).toList(); }
    List<Location> gold() { return plan.gold.stream().map(this::location).toList(); }

    private Location location(MansionPlan.Point point) {
        return new Location(world, point.x() + 0.5, point.y(), point.z() + 0.5);
    }

    void dispose(Location lobby) {
        if (world == null) {
            return;
        }
        world.getPlayers().forEach(player -> player.teleport(lobby));
        world.removePluginChunkTickets(plugin);
        var folder = world.getWorldPath().toAbsolutePath().normalize();
        var level = plugin.getServer().getLevelDirectory().toAbsolutePath().normalize();
        boolean separate = !level.startsWith(folder) && plugin.getServer().getWorlds().stream()
            .filter(other -> !other.equals(world))
            .noneMatch(other -> other.getWorldPath().toAbsolutePath().normalize().startsWith(folder));
        if (!plugin.getServer().unloadWorld(world, false) || !separate) {
            return;
        }
        Thread.ofVirtual().name("murdermystery-world-cleanup").start(() -> {
            try (var paths = Files.walk(folder)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            } catch (IOException error) {
                plugin.getLogger().log(Level.WARNING, "Could not delete discarded mansion " + folder, error);
            }
        });
    }
}
