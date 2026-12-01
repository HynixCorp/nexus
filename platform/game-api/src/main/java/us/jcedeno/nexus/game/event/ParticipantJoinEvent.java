package us.jcedeno.nexus.game.event;

import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.participant.Participant;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/** Signals a participant admission or reconnection. */
public final class ParticipantJoinEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final GameSession session;
    private final Participant participant;

    public ParticipantJoinEvent(GameSession session, Participant participant) {
        this.session = session;
        this.participant = participant;
    }

    public GameSession session() { return session; }
    public Participant participant() { return participant; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
