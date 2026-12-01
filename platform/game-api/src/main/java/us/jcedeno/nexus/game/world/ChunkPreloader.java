package us.jcedeno.nexus.game.world;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.bukkit.*;
import org.bukkit.plugin.Plugin;

/** Visits batches of asynchronously loaded chunks on the main thread, with a tick between batches. */
public final class ChunkPreloader {
    private ChunkPreloader() {}

    public static CompletableFuture<Void> preload(Plugin plugin, Cuboid bounds, int batchSize) {
        return visit(plugin, bounds, batchSize, chunk -> {});
    }

    public static CompletableFuture<Void> visit(Plugin plugin, Cuboid bounds, int batchSize, Consumer<Chunk> visitor) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Start chunk visit on main thread");
        if (batchSize < 1 || batchSize > 256) throw new IllegalArgumentException("batchSize must be 1..256");
        var done = WorldTasks.<Void>future(plugin);
        class Batch implements Runnable {
            int x = bounds.minX() >> 4, z = bounds.minZ() >> 4;
            public void run() {
                if (done.isDone()) return;
                try {
                    var requests = new ArrayList<CompletableFuture<Chunk>>();
                    while (z <= bounds.maxZ() >> 4 && requests.size() < batchSize) {
                        requests.add(bounds.world().getChunkAtAsync(x, z));
                        if (++x > bounds.maxX() >> 4) { x = bounds.minX() >> 4; z++; }
                    }
                    CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new)).thenRun(() -> {
                        // Paper completes getChunkAtAsync on the main thread.
                        if (done.isDone()) return;
                        for (var request : requests) visitor.accept(request.join());
                        if (z > bounds.maxZ() >> 4) done.complete(null);
                        else Bukkit.getScheduler().runTask(plugin, this);
                    }).exceptionally(error -> { done.completeExceptionally(error); return null; });
                } catch (RuntimeException error) { done.completeExceptionally(error); }
            }
        }
        new Batch().run();
        return done;
    }
}
