package us.jcedeno.nexus.core.persistence;

import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Synchronous barrier after Paper has flushed its world and player data for an online snapshot.
 * Listeners enqueue a final checkpoint of their main-thread state without changing that state.
 * Background writers must leave their durable files stable after the checkpoint completes.
 */
public final class SnapshotPrepareEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();

    private final ArrayList<CompletableFuture<?>> checkpoints = new ArrayList<>();
    private boolean sealed;

    SnapshotPrepareEvent() {}

    /**
     * Registers a checkpoint during event dispatch. The supplier runs on the server thread.
     * Its stage must complete using only background work. A failure or missed deadline aborts
     * the snapshot. Throwing outside this method is handled by Bukkit's event dispatcher.
     */
    public void flush(Supplier<? extends CompletionStage<?>> checkpoint) {
        if (sealed) throw new IllegalStateException("Snapshot preparation event has finished");
        try {
            checkpoints.add(Objects.requireNonNull(checkpoint.get()).toCompletableFuture());
        } catch (RuntimeException failure) {
            checkpoints.add(CompletableFuture.failedFuture(failure));
        }
    }

    CompletableFuture<Void> completion() {
        sealed = true;
        return CompletableFuture.allOf(checkpoints.toArray(CompletableFuture<?>[]::new));
    }

    /** Returns handlers for the synchronous preparation event. */
    @Override public HandlerList getHandlers() { return HANDLERS; }

    /** Returns handlers used by Bukkit's listener registration. */
    public static HandlerList getHandlerList() { return HANDLERS; }
}
