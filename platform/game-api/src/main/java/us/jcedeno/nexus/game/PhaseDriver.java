package us.jcedeno.nexus.game;

import java.util.List;
import java.util.Objects;
import java.util.ArrayDeque;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import org.bukkit.event.Listener;
import us.jcedeno.nexus.game.phase.Phase;

/** Serializes transitions requested by enter, exit or event callbacks. */
final class PhaseDriver {
    private final Consumer<Listener> register;
    private final Consumer<Listener> unregister;
    private final BiConsumer<Phase, Phase> changed;
    private final ArrayDeque<Phase> pending = new ArrayDeque<>();
    private Phase current;
    private long ticks;
    private boolean switching;
    private boolean closed;
    private boolean exiting;
    private List<Listener> active = List.of();

    PhaseDriver(Consumer<Listener> register, Consumer<Listener> unregister, BiConsumer<Phase, Phase> changed) {
        this.register = register;
        this.unregister = unregister;
        this.changed = changed;
    }

    void transition(Phase next) {
        if (closed) throw new IllegalStateException("phase driver closed");
        pending.add(Objects.requireNonNull(next));
        if (switching) return;
        switching = true;
        try {
            while (!pending.isEmpty()) {
                next = pending.remove();
                Phase previous = current;
                exitCurrent();
                if (closed) return;
                current = next;
                ticks = 0;
                active = List.copyOf(next.listeners());
                active.forEach(register);
                changed.accept(previous, next);
                if (!closed) next.onEnter();
            }
        } catch (RuntimeException failure) {
            try {
                close();
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        } finally {
            pending.clear();
            switching = false;
        }
    }

    private void exitCurrent() {
        Phase previous = current;
        if (previous == null || exiting) return;
        exiting = true;
        // Keep the exiting phase visible to callbacks; nested transitions are queued.
        try {
            previous.onExit();
        } finally {
            active.forEach(unregister);
            active = List.of();
            current = null;
            exiting = false;
        }
    }

    void close() {
        if (closed) return;
        closed = true;
        pending.clear();
        exitCurrent();
    }

    void tick() { if (!closed && current != null) current.onTick(++ticks); }
    Phase current() { return current; }
    long ticks() { return ticks; }
}
