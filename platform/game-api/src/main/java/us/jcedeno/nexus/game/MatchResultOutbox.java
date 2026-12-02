package us.jcedeno.nexus.game;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Timestamp;
import com.google.protobuf.util.JsonFormat;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import us.jcedeno.nexus.core.status.RankedResultReview;
import us.jcedeno.nexus.core.status.ServerStatus;
import us.jcedeno.nexus.proto.v1.MatchResult;

/**
 * Main-thread, single-match outbox. Retries the exact submitted protobuf, with at most one RPC in
 * flight. Flush releases recycling on acknowledgment or timeout. Delivery continues until success
 * or plugin disable even if shutdown has already been requested.
 */
public final class MatchResultOutbox {
    private final Plugin plugin;
    private final ServerStatus status;
    private final long flushTicks;
    private final CompletableFuture<Void> flushGate = new CompletableFuture<>();
    private MatchResult pending;
    private boolean submitted;
    private long retryTicks = 20;
    private BukkitTask deadline;

    /** Creates an empty outbox for one match. A zero-second flush permits immediate recycling. */
    public MatchResultOutbox(Plugin plugin, ServerStatus status, int flushSeconds) {
        if (flushSeconds < 0) throw new IllegalArgumentException("Negative result flush timeout");
        this.plugin = Objects.requireNonNull(plugin);
        this.status = Objects.requireNonNull(status);
        flushTicks = 20L * flushSeconds;
    }

    /** Begins delivery. Call once on the main thread with the match's stable result ID populated. */
    public void submit(MatchResult result) {
        if (submitted) throw new IllegalStateException("Match result already submitted");
        if (result.getResultId().isBlank()) throw new IllegalArgumentException("Missing match result id");
        submitted = true;
        var finished = Instant.now();
        pending = result.hasFinishedAt() ? result : result.toBuilder()
            .setFinishedAt(Timestamp.newBuilder().setSeconds(finished.getEpochSecond()).setNanos(finished.getNano()))
            .build();
        if (pending.getMode().contains("ranked") && pending.getReviewParticipantUuid().isEmpty()) {
            var review = Bukkit.getServicesManager().load(RankedResultReview.class);
            if (review != null) {
                var end = pending.getFinishedAt();
                review.flaggedParticipant(pending, Instant.ofEpochSecond(end.getSeconds(), end.getNanos()))
                    .ifPresent(id -> pending = pending.toBuilder().setReviewParticipantUuid(id).build());
            }
        }
        attempt();
    }

    private void attempt() {
        CompletableFuture<Void> response;
        try {
            response = status.reportMatchResult(pending);
        } catch (RuntimeException failure) {
            completed(failure);
            return;
        }
        response.whenComplete((ignored, failure) -> {
            if (Bukkit.isPrimaryThread()) completed(failure);
            else {
                // The plugin may be disabled between an RPC completion and this scheduler hop.
                try {
                    Bukkit.getScheduler().runTask(plugin, () -> completed(failure));
                } catch (IllegalPluginAccessException disabled) {
                    if (plugin.isEnabled()) throw disabled;
                }
            }
        });
    }

    private void completed(Throwable failure) {
        if (failure == null) {
            pending = null;
            if (deadline != null) deadline.cancel();
            flushGate.complete(null);
            return;
        }
        plugin.getLogger().log(Level.WARNING, "Failed to deliver match result " + pending.getResultId()
            + ", retrying in " + retryTicks + " ticks", failure);
        Bukkit.getScheduler().runTaskLater(plugin, this::attempt, retryTicks);
        retryTicks = Math.min(200, retryTicks * 2);
    }

    /** Runs the main-thread callback when empty or when the configured flush period elapses. */
    public void flush(Runnable onDrainedOrTimeout) {
        if (pending == null || flushGate.isDone()) {
            onDrainedOrTimeout.run();
            return;
        }
        if (flushTicks == 0) {
            timeout();
            onDrainedOrTimeout.run();
            return;
        }
        if (deadline == null) deadline = Bukkit.getScheduler().runTaskLater(plugin, this::timeout, flushTicks);
        flushGate.thenRun(onDrainedOrTimeout);
    }

    private void timeout() {
        logPending("Match result flush timed out; proceeding with recycle");
        flushGate.complete(null);
    }

    /** Records a recoverable copy if the plugin is disabled before the agent acknowledges delivery. */
    public void logPending(String reason) {
        if (pending == null) return;
        try {
            String json = JsonFormat.printer().alwaysPrintFieldsWithNoPresence().omittingInsignificantWhitespace().print(pending);
            plugin.getLogger().severe(reason + ": " + json);
        } catch (InvalidProtocolBufferException failure) {
            plugin.getLogger().log(Level.SEVERE, reason + ": " + pending, failure);
        }
    }
}
