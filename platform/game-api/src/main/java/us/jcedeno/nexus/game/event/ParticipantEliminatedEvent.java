package us.jcedeno.nexus.game.event;

import java.util.Optional;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.participant.Participant;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/** Signals elimination after kill and assist credit have been assigned. */
public final class ParticipantEliminatedEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final GameSession session;
    private final Participant participant;
    private final EliminationCause cause;
    private final Optional<Participant> killer;

    public ParticipantEliminatedEvent(GameSession session, Participant participant, EliminationCause cause, Optional<Participant> killer) {
        this.session = session;
        this.participant = participant;
        this.cause = cause;
        this.killer = killer;
    }

    public GameSession session() { return session; }
    public Participant participant() { return participant; }
    public EliminationCause cause() { return cause; }
    public Optional<Participant> killer() { return killer; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
