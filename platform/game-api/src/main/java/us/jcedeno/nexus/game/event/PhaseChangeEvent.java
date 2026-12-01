package us.jcedeno.nexus.game.event;

import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.phase.Phase;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/** Signals a phase change. The previous phase is null on startup. */
public final class PhaseChangeEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final GameSession session;
    private final Phase previous;
    private final Phase current;

    public PhaseChangeEvent(GameSession session, Phase previous, Phase current) {
        this.session = session;
        this.previous = previous;
        this.current = current;
    }

    public GameSession session() { return session; }
    public Phase previous() { return previous; }
    public Phase current() { return current; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
