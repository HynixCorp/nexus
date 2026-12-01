package us.jcedeno.nexus.game.world;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Iterator;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import org.bukkit.Chunk;
import org.bukkit.World;

/** A server-thread queue of ordered Paper chunk requests with bounded concurrency. */
public final class ChunkLoadQueue<T> {
    /** Chunk coordinates, as opposed to block coordinates. */
    public record Position(int x, int z) {}
    /** A completed request paired with its caller's build data. */
    public record Loaded<T>(T job, Chunk chunk) {}

    private record Request<T>(T job, CompletableFuture<Chunk> future) {}

    private final World world;
    private final Iterator<T> jobs;
    private final Function<T, Position> position;
    private final int limit;
    private final ArrayDeque<Request<T>> requests = new ArrayDeque<>();

    public ChunkLoadQueue(World world, Collection<T> jobs, Function<T, Position> position, int limit) {
        if (limit < 1) throw new IllegalArgumentException("Chunk request limit must be positive");
        this.world = world;
        this.jobs = java.util.List.copyOf(jobs).iterator();
        this.position = position;
        this.limit = limit;
    }

    /** Starts requests up to the limit using Paper's asynchronous chunk loader. */
    public void request() {
        while (jobs.hasNext() && requests.size() < limit) {
            T job = jobs.next();
            Position chunk = position.apply(job);
            requests.add(new Request<>(job, world.getChunkAtAsync(chunk.x(), chunk.z(), true)));
        }
    }

    /** Retrieves the first request if ready, preserving its failure and never waiting for I/O. */
    public Loaded<T> pollReady() {
        var next = requests.peek();
        if (next == null || !next.future().isDone()) return null;
        var chunk = next.future().join();
        requests.remove();
        return new Loaded<>(next.job(), chunk);
    }

    /** True after the last requested chunk has been consumed. */
    public boolean exhausted() { return requests.isEmpty() && !jobs.hasNext(); }
}
