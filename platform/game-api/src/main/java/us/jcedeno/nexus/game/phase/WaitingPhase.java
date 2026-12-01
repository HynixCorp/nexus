package us.jcedeno.nexus.game.phase;

import java.util.List;
import java.util.function.Supplier;
import org.bukkit.event.Listener;
import us.jcedeno.nexus.game.*;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.proto.v1.GameState;

/** Protected lobby. Creates a fresh countdown as soon as enough players are online. */
public class WaitingPhase implements Phase {
    protected final GameSession session;
    private final Supplier<Phase> playing;
    protected final int minimum;
    public WaitingPhase(GameSession session, Supplier<Phase> playing) {
        this.session = session;
        this.playing = playing;
        minimum = GameSettings.of(session).integer("game.min-players", session.definition().minPlayers(), 1, session.definition().maxPlayers());
    }
    public String id() { return "waiting"; }
    public GameState gameState() { return GameState.GAME_STATE_WAITING; }
    public List<Listener> listeners() { return List.of(new LobbyProtection()); }
    protected long ready() {
        return session.participants().stream().filter(p -> p.state() == Participant.State.ALIVE).count();
    }
    public void onTick(long ticks) {
        if (ready() >= minimum) session.transition(new CountdownPhase(session, () -> this, playing));
    }
}
