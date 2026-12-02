package us.jcedeno.nexus.core.status;

import com.google.protobuf.Timestamp;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.regex.Pattern;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.core.NexusApi;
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
    private final Map<UUID, PlayerDeltas> active = new HashMap<>();
    private final ArrayDeque<SessionResult> pending = new ArrayDeque<>();
    private long windowStart;
    private long nextAttempt;
    private int retryDelay = 1;
    private CompletableFuture<Throwable> delivery;

    /** Starts one reporter per backend in the game plugin's {@code onEnable}, on the server thread. */
    public static SessionReporter start(Plugin plugin) {
        NexusApi api = NexusApi.get();
        return new SessionReporter(plugin, api.status()::reportSessionResult, Clock.systemUTC(), !api.standalone());
    }

    SessionReporter(Plugin plugin, Function<SessionResult, CompletableFuture<Void>> send, Clock clock, boolean managed) {
        this.plugin = Objects.requireNonNull(plugin);
        this.send = send;
        this.clock = clock;
        this.managed = managed;
        windowStart = startOfWindow(now());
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
        active.computeIfAbsent(player, ignored -> new PlayerDeltas()).add(key, delta);
    }

    private void rotate(long current) {
        if (current <= windowStart) return;
        if (!active.isEmpty()) {
            var result = SessionResult.newBuilder().setWindowStart(Timestamp.newBuilder().setSeconds(windowStart));
            active.forEach((player, stats) -> result.putStats(player.toString(),
                StatDeltas.newBuilder().putAllDeltas(stats.keys).build()));
            pending.addLast(result.build());
            active.clear();
        }
        windowStart = current;
    }

    private void flush() {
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
            if (now >= Math.max(nextAttempt, end + DELIVERY_GRACE_SECONDS)) {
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
        retryDelay = 1;
        nextAttempt = 0;
    }

    private static boolean retryable(Throwable failure) {
        Throwable cause = failure instanceof CompletionException ? failure.getCause() : failure;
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

        private void add(String key, long delta) {
            if (keys.size() == MAX_KEYS && !keys.containsKey(key)) return;
            long old = keys.getOrDefault(key, 0L);
            long increase = Math.min(delta, Math.min(MAX_KEY_DELTA - old, MAX_PLAYER_DELTA - total));
            if (increase > 0) {
                keys.put(key, old + increase);
                total += increase;
            }
        }
    }
}
