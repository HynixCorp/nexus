package us.jcedeno.nexus.uhc.world;

import static us.jcedeno.nexus.uhc.config.Rule.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import us.jcedeno.nexus.uhc.config.UhcSettings;

/** Tick-paced pregeneration and center flattening for the match world. */
public final class WorldPreparation {
    private static final int COLUMNS_PER_TICK = 12;
    private final MatchWorlds worlds;
    private final UhcSettings rules;
    private final List<CompletableFuture<Chunk>> generation = new ArrayList<>();
    private final Map<Long, CompletableFuture<Chunk>> centerChunks = new HashMap<>();
    private final int firstChunk;
    private final int chunkWidth;
    private int submitted;
    private int completed;
    private int columns;
    private int floor;
    private boolean created;
    private boolean centerReady;

    /** Creates a preparation task without requesting any chunks yet. */
    public WorldPreparation(MatchWorlds worlds, UhcSettings rules) {
        this.worlds = worlds;
        this.rules = rules;
        double radius = rules.number(BORDER_START) / 2.0;
        firstChunk = Math.floorDiv((int) Math.floor(-radius), 16);
        chunkWidth = Math.floorDiv((int) Math.ceil(radius) - 1, 16) - firstChunk + 1;
    }

    /** Advances preparation and returns true when scatter can start. */
    public boolean tick() {
        if (!created) {
            created = worlds.createNext();
            return false;
        }
        if (!centerReady) {
            prepareCenter();
            return false;
        }
        if (!rules.enabled(PREGEN)) {
            return true;
        }
        for (var iterator = generation.iterator(); iterator.hasNext();) {
            var request = iterator.next();
            if (request.isDone()) {
                request.join();
                iterator.remove();
                completed++;
            }
        }
        int total = chunkWidth * chunkWidth;
        if (Bukkit.getAverageTickTime() < rules.number(PREGEN_MSPT) && Bukkit.getTPS()[0] >= 17.0) {
            while (submitted < total && generation.size() < rules.number(PREGEN_IN_FLIGHT)) {
                int x = firstChunk + submitted % chunkWidth;
                int z = firstChunk + submitted / chunkWidth;
                generation.add(worlds.overworld().getChunkAtAsync(x, z, true));
                submitted++;
            }
        }
        return completed == total;
    }

    /** Overall completion fraction, including the initial center work. */
    public double progress() {
        if (!centerReady) {
            int width = rules.number(CENTER_RADIUS) * 2 + 1;
            return 0.05 * columns / (width * width);
        }
        return !rules.enabled(PREGEN) ? 1 : 0.05 + 0.95 * completed / (chunkWidth * chunkWidth);
    }

    /** Drains requests before unloading the target world on cancellation. */
    public boolean idle() {
        return generation.stream().allMatch(CompletableFuture::isDone)
                && centerChunks.values().stream().allMatch(CompletableFuture::isDone);
    }

    private void prepareCenter() {
        World world = worlds.overworld();
        int radius = rules.number(CENTER_RADIUS);
        if (centerChunks.isEmpty()) {
            for (int x = Math.floorDiv(-radius, 16); x <= Math.floorDiv(radius, 16); x++) {
                for (int z = Math.floorDiv(-radius, 16); z <= Math.floorDiv(radius, 16); z++) {
                    centerChunks.put(Chunk.getChunkKey(x, z), world.getChunkAtAsync(x, z, true));
                }
            }
            return;
        }
        if (centerChunks.values().stream().anyMatch(f -> !f.isDone())) {
            return;
        }
        if (columns == 0) {
            centerChunks.values().forEach(f -> f.join().addPluginChunkTicket(worlds.plugin()));
            floor = Math.clamp(world.getHighestBlockYAt(0, 0, HeightMap.MOTION_BLOCKING_NO_LEAVES),
                    world.getSeaLevel(), world.getMaxHeight() - 5);
        }
        int width = radius * 2 + 1;
        int total = width * width;
        for (int i = 0; i < COLUMNS_PER_TICK && columns < total; i++, columns++) {
            int x = columns % width - radius;
            int z = columns / width - radius;
            if (radius > 0 || !MatchWorlds.safeGround(world.getBlockAt(x, floor, z).getType())) {
                flatten(world, x, z);
            }
        }
        if (columns == total) {
            worlds.center(new Location(world, 0.5, floor + 1, 0.5));
            centerChunks.values().forEach(f -> f.join().removePluginChunkTicket(worlds.plugin()));
            centerReady = true;
        }
    }

    private void flatten(World world, int x, int z) {
        int top = world.getHighestBlockYAt(x, z, HeightMap.WORLD_SURFACE);
        for (int y = Math.min(world.getMaxHeight() - 1, Math.max(floor + 3, top + 1)); y > floor; y--) {
            var block = world.getBlockAt(x, y, z);
            if (!block.getType().isAir()) {
                block.setType(Material.AIR, false);
            }
        }
        world.getBlockAt(x, floor, z).setType(Material.GRASS_BLOCK, false);
        for (int y = floor - 1; y >= Math.max(world.getMinHeight(), floor - 4)
                && !world.getBlockAt(x, y, z).getType().isSolid(); y--) {
            world.getBlockAt(x, y, z).setType(Material.DIRT, false);
        }
    }
}
