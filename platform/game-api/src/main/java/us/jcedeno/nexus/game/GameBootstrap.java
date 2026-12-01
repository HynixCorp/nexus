package us.jcedeno.nexus.game;

import java.util.function.Function;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.game.phase.Phase;

/**
 * Wires a game plugin into the framework:
 *
 * <pre>{@code
 * public final class SkyWarsPlugin extends JavaPlugin {
 *   public void onEnable() {
 *     GameBootstrap.start(this, DEFINITION, session -> new WaitingPhase(session, () -> new BattlePhase(session)));
 *   }
 * }
 * }</pre>
 *
 * Responsibilities: create the {@link GameSession}, register join/quit routing, drive phase ticks,
 * publish GameState to the platform and (for ephemeral servers) recycle the server after the game.
 */
public final class GameBootstrap {
    private GameBootstrap() {}

    public static GameSession start(JavaPlugin plugin, GameDefinition definition, Function<GameSession, Phase> initialPhase) {
        if (!org.bukkit.Bukkit.isPrimaryThread()) throw new IllegalStateException("Start the game on the server thread");
        var session = new DefaultGameSession(plugin, definition);
        session.start(initialPhase.apply(session));
        return session;
    }
}
