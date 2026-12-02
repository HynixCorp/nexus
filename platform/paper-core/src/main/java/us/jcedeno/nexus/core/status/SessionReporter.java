package us.jcedeno.nexus.core.status;

import com.google.protobuf.Timestamp;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.regex.Pattern;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.persistence.SnapshotPrepareEvent;
import us.jcedeno.nexus.proto.v1.SessionResult;
import us.jcedeno.nexus.proto.v1.StatDeltas;

/** Batches server-thread counters for an opted-in official realm or continuous game. */
public final class SessionReporter {
    private static final int WINDOW_SECONDS = 60;
    private static final int MAX_AGE_SECONDS = 120;
    private static final int DELIVERY_GRACE_SECONDS = 5;
    private static final int MAX_PLAYERS = 256;
    private static final int MAX_KEYS = 32;
    private static final int MAX_KEY_DELTA = 64;
    private static final int MAX_PLAYER_DELTA = 256;
    private static final Pattern STAT_KEY = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    private final Plugin plugin;
    private final Function<SessionResult, CompletableFuture<Void>> send;
    private final Clock clock;
    private final boolean managed;
    private final SessionJournal journal;
    private CompletableFuture<List<SessionResult>> loading;
    private List<SessionResult> durable = List.of();
    private Checkpoint write;
    private boolean dirty;

    private record Checkpoint(List<SessionResult> windows, CompletableFuture<Void> flushed) {}
    private final Map<UUID, PlayerDeltas> active = new HashMap<>();
    private final ArrayDeque<SessionResult> pending = new ArrayDeque<>();
    private long windowStart;
    private long nextAttempt;
    private int retryDelay = 1;
    private CompletableFuture<Throwable> delivery;

    /** Starts one reporter per backend in the game plugin's {@code onEnable}, on the server thread. */
    public static SessionReporter start(Plugin plugin) {
        NexusApi api = NexusApi.get();
        var journal = api.standalone() ? null : new SessionJournal(
            plugin.getDataFolder().toPath().resolve("session-results.bin"), ForkJoinPool.commonPool());
        return new SessionReporter(plugin, api.status()::reportSessionResult, Clock.systemUTC(), !api.standalone(), journal);
    }

    SessionReporter(Plugin plugin, Function<SessionResult, CompletableFuture<Void>> send, Clock clock, boolean managed) {
        this(plugin, send, clock, managed, null);
    }

    SessionReporter(Plugin plugin, Function<SessionResult, CompletableFuture<Void>> send, Clock clock,
                    boolean managed, SessionJournal journal) {
        this.plugin = Objects.requireNonNull(plugin);
        this.send = send;
        this.clock = clock;
        this.managed = managed;
        windowStart = startOfWindow(now());
        this.journal = journal;
        if (journal != null) {
            loading = journal.load();
            loading.whenComplete((ignored, error) -> {
                if (error != null) plugin.getLogger().log(Level.SEVERE, "Could not load session journal", error);
            });
            plugin.getServer().getPluginManager().registerEvents(new JournalLifecycle(), plugin);
        }
        if (managed) plugin.getServer().getScheduler().runTaskTimer(plugin, this::flush, 20, 20);
    }

    /**
     * Adds a positive counter delta on the server thread. The window caps each key at 64 and the
     * player's total at 256. Zero is ignored. Keys, deltas and player IDs must be valid.
     */
    public void add(UUID player, String key, long delta) {
        Objects.requireNonNull(player);
        if (!STAT_KEY.matcher(key).matches() || delta < 0 || player.getMostSignificantBits() == 0 && player.getLeastSignificantBits() == 0) {
            throw new IllegalArgumentException("Invalid session stat");
        }
        if (!managed || delta == 0) return;
        long current = startOfWindow(now());
        rotate(current);
        if (current != windowStart || active.size() == MAX_PLAYERS && !active.containsKey(player)) return;
        dirty |= active.computeIfAbsent(player, ignored -> new PlayerDeltas()).add(key, delta);
    }

    private void rotate(long current) {
        if (current <= windowStart) return;
        if (!active.isEmpty()) {
            pending.addLast(encode(windowStart, active));
            active.clear();
        }
        windowStart = current;
    }

    private void flush() {
        if (!recover()) return;
        try {
            deliver();
        } finally {
            if (journal != null) checkpoint(false);
        }
    }

    private void deliver() {
        long now = now();
        rotate(startOfWindow(now));
        if (delivery != null) {
            if (!delivery.isDone()) return;
            Throwable failure = delivery.getNow(null);
            delivery = null;
            if (failure != null && retryable(failure)) {
                nextAttempt = now + retryDelay;
                retryDelay = Math.min(10, retryDelay * 2);
            } else {
                if (failure != null) plugin.getLogger().log(Level.WARNING, "Session result rejected", failure);
                removePending();
            }
        }
        while (!pending.isEmpty()) {
            long end = pending.getFirst().getWindowStart().getSeconds() + WINDOW_SECONDS;
            if (now > end + MAX_AGE_SECONDS) {
                plugin.getLogger().warning("Session result expired before delivery for the window ending " + end);
                removePending();
                continue;
            }
            if (now >= Math.max(nextAttempt, end + DELIVERY_GRACE_SECONDS)
                && (journal == null || durable.contains(pending.getFirst()))) {
                try {
                    delivery = send.apply(pending.getFirst()).handle((ignored, failure) -> failure);
                } catch (RuntimeException failure) {
                    delivery = CompletableFuture.completedFuture(failure);
                }
            }
            return;
        }
    }

    private void removePending() {
        pending.removeFirst();
        dirty = true;
        retryDelay = 1;
        nextAttempt = 0;
    }

    private boolean recover() {
        if (loading == null) return true;
        if (!loading.isDone()) return false;
        if (loading.isCompletedExceptionally()) return false;
        durable = loading.join();
        loading = null;
        if (durable.isEmpty()) return true;

        var local = windows();
        active.clear();
        pending.clear();
        windowStart = Math.max(windowStart, startOfWindow(now()));
        var restored = new TreeMap<Long, Map<UUID, PlayerDeltas>>();
        for (var results : List.of(durable, local)) {
            for (var result : results) {
                long start = result.getWindowStart().getSeconds();
                if (expired(start, now())) continue;
                var players = restored.computeIfAbsent(start, ignored -> new HashMap<>());
                result.getStatsMap().forEach((id, stats) -> {
                    UUID player = UUID.fromString(id);
                    if (players.size() == MAX_PLAYERS && !players.containsKey(player)) return;
                    var deltas = players.computeIfAbsent(player, ignored -> new PlayerDeltas());
                    stats.getDeltasMap().forEach(deltas::add);
                });
            }
        }
        restored.forEach((start, players) -> {
            if (start == windowStart) active.putAll(players);
            else if (start < windowStart) pending.addLast(encode(start, players));
        });
        dirty = true;
        return true;
    }

    private List<SessionResult> windows() {
        long now = now();
        var windows = new ArrayList<SessionResult>();
        pending.stream().filter(result -> !expired(result.getWindowStart().getSeconds(), now)).forEach(windows::add);
        if (!active.isEmpty() && !expired(windowStart, now)) windows.add(encode(windowStart, active));
        return List.copyOf(windows);
    }

    private static boolean expired(long start, long now) {
        return now > start + WINDOW_SECONDS + MAX_AGE_SECONDS;
    }

    private static SessionResult encode(long start, Map<UUID, PlayerDeltas> players) {
        var result = SessionResult.newBuilder().setWindowStart(Timestamp.newBuilder().setSeconds(start));
        players.forEach((player, stats) -> result.putStats(player.toString(),
            StatDeltas.newBuilder().putAllDeltas(stats.keys).build()));
        return result.build();
    }

    private CompletableFuture<Void> checkpoint(boolean force) {
        if (write != null && write.flushed().isDone()) {
            try {
                write.flushed().join();
                durable = write.windows();
            } catch (CompletionException failure) {
                plugin.getLogger().log(Level.WARNING, "Could not checkpoint session windows", failure);
                dirty = true;
            }
            write = null;
        }
        if (dirty && (force || write == null)) {
            var windows = windows();
            write = new Checkpoint(windows, journal.write(windows));
            dirty = false;
        }
        return write == null ? CompletableFuture.completedFuture(null) : write.flushed();
    }

    private final class JournalLifecycle implements Listener {
        @EventHandler public void prepare(SnapshotPrepareEvent event) {
            event.flush(() -> {
                if (!recover()) throw new IllegalStateException("Session journal unavailable");
                return checkpoint(true);
            });
        }

        @EventHandler public void disable(PluginDisableEvent event) {
            if (event.getPlugin() != plugin) return;
            try {
                if (loading != null) loading.get(3, TimeUnit.SECONDS);
                if (recover()) checkpoint(true).get(3, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception failure) {
                plugin.getLogger().log(Level.WARNING, "Could not flush session journal on shutdown", failure);
            }
        }
    }

    private static boolean retryable(Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
        if (!(cause instanceof NexusRpcException rpc)) return !(cause instanceof UnsupportedOperationException);
        return !switch (rpc.code()) {
            case "already_exists", "invalid_argument", "permission_denied", "unimplemented", "failed_precondition" -> true;
            default -> false;
        };
    }

    private long now() {
        return clock.instant().getEpochSecond();
    }

    private static long startOfWindow(long seconds) {
        return seconds - Math.floorMod(seconds, WINDOW_SECONDS);
    }

    private static final class PlayerDeltas {
        private final Map<String, Long> keys = new HashMap<>();
        private long total;

        private boolean add(String key, long delta) {
            if (keys.size() == MAX_KEYS && !keys.containsKey(key)) return false;
            long old = keys.getOrDefault(key, 0L);
            long increase = Math.min(delta, Math.min(MAX_KEY_DELTA - old, MAX_PLAYER_DELTA - total));
            if (increase > 0) {
                keys.put(key, old + increase);
                total += increase;
            }
            return increase > 0;
        }
    }
}
