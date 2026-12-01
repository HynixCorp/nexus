package us.jcedeno.nexus.uhc.scenario;

import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.game.GameSession;

/** What a scenario may access. Extend (do not replace) as the UHC core grows. */
public interface ScenarioContext {
    Plugin plugin();
    GameSession session();
    /** True after the game started (scatter finished). */
    boolean started();
    /** True once PvP is enabled. */
    boolean pvpEnabled();
    /** Seconds since the game started. */
    long elapsedSeconds();
}
