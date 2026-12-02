package us.jcedeno.nexus.lobby;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Coalesces reads and retains completed results briefly. Call from the server thread. */
final class AsyncCache<K, V> {
    private record Entry<V>(CompletableFuture<V> value, long refreshAt) {}

    private final Map<K, Entry<V>> entries = new HashMap<>();
    private final long ttl;

    AsyncCache(Duration ttl) {
        this.ttl = ttl.toNanos();
    }

    CompletableFuture<V> get(K key, Supplier<CompletableFuture<V>> load) {
        long now = System.nanoTime();
        Entry<V> current = entries.get(key);
        if (current != null && (!current.value().isDone() || now < current.refreshAt())) return current.value();
        CompletableFuture<V> value = load.get();
        entries.put(key, new Entry<>(value, now + ttl));
        return value;
    }

    void invalidate(K key) {
        entries.remove(key);
    }
}
