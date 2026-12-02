package us.jcedeno.nexus.tntgames;

import java.util.Comparator;
import java.util.HashSet;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;

/** Each tile keeps its first contact and is drained in deadline order, even after a tick jump. */
final class BlockVanishQueue<K> {
    private record Pending<K>(K key, UUID player, long deadline, long sequence) {}

    private final Set<K> queued = new HashSet<>();
    private final PriorityQueue<Pending<K>> deadlines = new PriorityQueue<>(
        Comparator.<Pending<K>>comparingLong(Pending::deadline).thenComparingLong(Pending::sequence));
    private long sequence;

    void schedule(K key, UUID player, long deadline) {
        if (queued.add(key)) deadlines.add(new Pending<>(key, player, deadline, sequence++));
    }

    boolean contains(K key) {
        return queued.contains(key);
    }

    void expire(long now, BiConsumer<K, UUID> remove) {
        while (!deadlines.isEmpty() && deadlines.element().deadline() <= now) {
            var due = deadlines.remove();
            queued.remove(due.key());
            remove.accept(due.key(), due.player());
        }
    }

    void clear() {
        queued.clear();
        deadlines.clear();
        sequence = 0;
    }
}
