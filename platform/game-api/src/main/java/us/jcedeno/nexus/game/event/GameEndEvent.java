package us.jcedeno.nexus.game.event;

import java.util.List;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.proto.v1.MatchResult;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/** Carries the final immutable match result. */
public final class GameEndEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final GameSession session;
    private final List<Participant> winners;
    private final MatchResult result;

    public GameEndEvent(GameSession session, List<Participant> winners, MatchResult result) {
        this.session = session;
        this.winners = List.copyOf(winners);
        this.result = result;
    }

    public GameSession session() { return session; }
    public List<Participant> winners() { return winners; }
    public MatchResult result() { return result; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
