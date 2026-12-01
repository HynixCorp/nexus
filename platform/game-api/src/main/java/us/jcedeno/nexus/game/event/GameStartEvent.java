package us.jcedeno.nexus.game.event;

import us.jcedeno.nexus.game.GameSession;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/** Fired once when the match first enters play. */
public final class GameStartEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final GameSession session;

    public GameStartEvent(GameSession session) {
        this.session = session;
    }

    public GameSession session() { return session; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
