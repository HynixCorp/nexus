package us.jcedeno.nexus.uhc.scenario;

import java.util.List;
import org.bukkit.Material;
import org.bukkit.event.Listener;

/**
 * A toggleable UHC rule modifier (CutClean, Timber, ...). Implementations live in
 * {@code scenario.impl} and are registered in {@code impl.BuiltinScenarios}.
 *
 * <p>Lifecycle: {@link #enable(ScenarioContext)} when toggled on (pre-game or mid-game),
 * {@link #disable()} when toggled off or the game ends. Listeners from {@link #listeners()} are
 * registered by the ScenarioManager while enabled. Scenarios must not keep static state.
 */
public interface Scenario {
    /** Stable lowercase id used in settings ("uhc.scenarios=cutclean,timber"). */
    String id();
    String displayName();
    /** Short MiniMessage description lines for the scenario menu/explain command. */
    List<String> description();
    Material icon();
    /** Ids of scenarios this one cannot run with. */
    default List<String> incompatibleWith() { return List.of(); }

    default void enable(ScenarioContext context) {}
    default void disable() {}
    default List<Listener> listeners() { return List.of(); }
}
