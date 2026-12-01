package us.jcedeno.nexus.uhc.match;

import java.util.Locale;
import us.jcedeno.nexus.proto.v1.GameState;
import static us.jcedeno.nexus.proto.v1.GameState.*;

/** Match stages and the corresponding state visible to the network. */
public enum UhcStage {
    LOBBY(GAME_STATE_WAITING),
    COUNTDOWN(GAME_STATE_STARTING),
    PREPARING(GAME_STATE_STARTING),
    SCATTER(GAME_STATE_STARTING),
    GRACE(GAME_STATE_IN_GAME),
    PVP(GAME_STATE_IN_GAME),
    MEETUP(GAME_STATE_IN_GAME),
    DEATHMATCH(GAME_STATE_IN_GAME),
    ENDING(GAME_STATE_ENDING);

    private final GameState state;

    UhcStage(GameState state) { this.state = state; }

    /** State published to the lobby and matchmaker. */
    public GameState state() { return state; }

    /** Phase and translation ID. */
    public String id() { return name().toLowerCase(Locale.ROOT); }

    /** Whether participants are now committed to the match. */
    public boolean locked() { return ordinal() >= SCATTER.ordinal(); }

    /** Whether survival rules and scenarios are active. */
    public boolean playing() { return state == GAME_STATE_IN_GAME; }
}
