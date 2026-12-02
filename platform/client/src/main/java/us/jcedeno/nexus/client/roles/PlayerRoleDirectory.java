package us.jcedeno.nexus.client.roles;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * The current network roles of the players a proxy or server is tracking, kept in step with the control plane.
 *
 * <p>Every read is numbered when it starts. A result is applied only when no read that started later has already
 * been applied for that player, so an overtaken reply cannot restore stale roles. Reads for a player who is no
 * longer tracked, or who rejoined after the read started, are dropped. A failed read keeps the previous roles.
 * The listener runs on the thread that completes the read, once per actual change.
 */
public final class PlayerRoleDirectory {
    /** Most UUIDs the control plane accepts in one GetPlayerRoles call. */
    public static final int BATCH_SIZE = 200;

    /** Reads the roles of up to {@link #BATCH_SIZE} players, keyed by UUID string. Absent players hold no role. */
    @FunctionalInterface
    public interface Source {
        /** Starts the read. */
        CompletableFuture<Map<String, List<String>>> roles(List<String> uuids);
    }

    /** Receives a player's new roles after they changed. */
    @FunctionalInterface
    public interface Listener {
        /** Called once per change, outside any directory lock. */
        void changed(UUID player, List<String> roles);
    }

    private final Source source;
    private final Listener listener;
    private final LongSupplier nanoTime;
    private final AtomicLong tickets = new AtomicLong();
    private final ConcurrentHashMap<UUID, Entry> entries = new ConcurrentHashMap<>();

    /** Creates a directory backed by {@code source} that reports changes to {@code listener}. */
    public PlayerRoleDirectory(Source source, Listener listener) {
        this(source, listener, System::nanoTime);
    }

    /** Creates a directory with a custom monotonic clock, for tests. */
    public PlayerRoleDirectory(Source source, Listener listener, LongSupplier nanoTime) {
        this.source = Objects.requireNonNull(source, "source");
        this.listener = Objects.requireNonNull(listener, "listener");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
    }

    /** Starts tracking a player. Reads that started earlier are ignored. Tracking an already tracked player keeps its roles. */
    public void track(UUID player) {
        entries.computeIfAbsent(player, ignored -> new Entry(tickets.get(), nanoTime.getAsLong()));
    }

    /** Stops tracking a player and drops its roles. */
    public void forget(UUID player) {
        entries.remove(player);
    }

    /** Whether the player is tracked. */
    public boolean tracked(UUID player) {
        return entries.containsKey(player);
    }

    /** The player's last applied roles, empty when unknown or untracked. */
    public List<String> roles(UUID player) {
        Entry entry = entries.get(player);
        if (entry == null) return List.of();
        synchronized (entry) {
            return entry.roles;
        }
    }

    /** Numbers a read that starts now. Pass it to {@link #apply} with the read's result. */
    public long ticket() {
        return tickets.incrementAndGet();
    }

    /**
     * Applies roles read under {@code ticket}, such as roles returned at login.
     *
     * @return whether the roles were applied (not necessarily changed)
     */
    public boolean apply(UUID player, List<String> roles, long ticket) {
        Entry entry = entries.get(player);
        if (entry == null) return false;
        List<String> next = List.copyOf(new LinkedHashSet<>(roles));
        boolean changed;
        synchronized (entry) {
            if (ticket <= entry.floor || ticket <= entry.applied) return false;
            entry.applied = ticket;
            changed = !entry.roles.equals(next);
            entry.roles = next;
        }
        if (changed && entries.get(player) == entry) listener.changed(player, next);
        return true;
    }

    /** Reads one tracked player's roles and applies them. Completes with the roles current after the read. */
    public CompletableFuture<List<String>> refresh(UUID player) {
        return refreshAll(List.of(player)).thenApply(ignored -> roles(player));
    }

    /** Reads the roles of the tracked players among {@code players} in batches and applies them. */
    public CompletableFuture<Void> refreshAll(Collection<UUID> players) {
        List<UUID> wanted = players.stream().distinct().filter(entries::containsKey).toList();
        List<CompletableFuture<Void>> reads = new ArrayList<>();
        for (int start = 0; start < wanted.size(); start += BATCH_SIZE) {
            List<UUID> batch = wanted.subList(start, Math.min(wanted.size(), start + BATCH_SIZE));
            long ticket = ticket();
            CompletableFuture<Map<String, List<String>>> read;
            try {
                read = source.roles(batch.stream().map(UUID::toString).toList());
            } catch (RuntimeException failure) {
                read = CompletableFuture.failedFuture(failure);
            }
            reads.add(read.thenAccept(result -> batch.forEach(player ->
                apply(player, result.getOrDefault(player.toString(), List.of()), ticket))));
        }
        return CompletableFuture.allOf(reads.toArray(CompletableFuture[]::new));
    }

    /** Forgets tracked players outside {@code online} that started tracking more than {@code grace} ago. */
    public void retain(Collection<UUID> online, Duration grace) {
        Set<UUID> keep = Set.copyOf(online);
        long now = nanoTime.getAsLong();
        entries.entrySet().removeIf(e -> !keep.contains(e.getKey()) && now - e.getValue().trackedAt > grace.toNanos());
    }

    /** UUIDs currently tracked. */
    public Set<UUID> trackedPlayers() {
        return Set.copyOf(entries.keySet());
    }

    private static final class Entry {
        private final long floor;
        private final long trackedAt;
        private long applied;
        private List<String> roles = List.of();

        private Entry(long floor, long trackedAt) {
            this.floor = floor;
            this.trackedAt = trackedAt;
        }
    }
}
