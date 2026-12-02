package us.jcedeno.nexus.cosmetics;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import us.jcedeno.nexus.cosmetics.OwnershipProvider.Snapshot;

/** A session's control state runs on the Paper thread. Immutable snapshots can also be read by chat. */
final class Loadouts {
    enum Change { APPLIED, LOCKED, BUSY, UNAVAILABLE }

    private static final class Session {
        volatile Snapshot snapshot;
        boolean busy;
        boolean again;
    }

    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final OwnershipProvider provider;
    private final Executor worker;
    private final Executor mainThread;
    private final Consumer<Throwable> onFailure;

    Loadouts(OwnershipProvider provider, Executor worker, Executor mainThread, Consumer<Throwable> onFailure) {
        this.provider = provider;
        this.worker = worker;
        this.mainThread = mainThread;
        this.onFailure = onFailure;
    }

    Snapshot snapshot(UUID player) {
        var session = sessions.get(player);
        return session == null ? null : session.snapshot;
    }

    boolean busy(UUID player) {
        var session = sessions.get(player);
        return session != null && session.busy;
    }

    Catalog.Item equipped(UUID player, Catalog catalog, Catalog.Slot slot) {
        var snapshot = snapshot(player);
        return snapshot == null ? null : snapshot.equipped(catalog, slot);
    }

    void join(UUID player) {
        sessions.put(player, new Session());
        refresh(player, false);
    }

    void quit(UUID player) {
        sessions.remove(player);
    }

    void refresh(UUID player, boolean invalidated) {
        var session = sessions.get(player);
        if (session == null) return;
        if (invalidated) session.snapshot = null;
        if (session.busy) {
            session.again |= invalidated;
            return;
        }
        read(player, session, CompletableFuture.completedFuture(null), null);
    }

    void change(UUID player, Catalog.Item item, boolean equip, Consumer<Change> result) {
        var session = sessions.get(player);
        if (session == null) return;
        if (session.busy) {
            result.accept(Change.BUSY);
            return;
        }
        if (session.snapshot == null) {
            result.accept(Change.UNAVAILABLE);
            return;
        }
        if (!session.snapshot.owned().contains(item.id())) {
            result.accept(Change.LOCKED);
            return;
        }
        var mutation = CompletableFuture.supplyAsync(() -> provider.change(player, item, equip), worker)
            .thenCompose(future -> future);
        read(player, session, mutation, result);
    }

    private void read(UUID player, Session session, CompletableFuture<Void> mutation, Consumer<Change> result) {
        session.busy = true;
        var failure = mutation.handle((ignored, error) -> error);
        failure.thenComposeAsync(ignored -> provider.read(player), worker)
            .whenCompleteAsync((snapshot, error) -> {
                if (sessions.get(player) != session) return;
                session.busy = false;
                session.snapshot = error == null && !session.again ? snapshot : null;
                if (session.again) {
                    session.again = false;
                    refresh(player, false);
                }
                var problem = error == null ? failure.getNow(null) : error;
                if (problem != null) {
                    onFailure.accept(problem instanceof CompletionException && problem.getCause() != null
                        ? problem.getCause() : problem);
                }
                if (result != null) result.accept(problem == null ? Change.APPLIED : Change.UNAVAILABLE);
            }, mainThread);
    }

    void clear() {
        sessions.clear();
    }
}
