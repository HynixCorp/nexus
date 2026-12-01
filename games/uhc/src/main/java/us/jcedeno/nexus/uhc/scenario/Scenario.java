package us.jcedeno.nexus.uhc.scenario;

import java.util.List;
import java.util.Map;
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

    /** Rules activated with this pack. */
    default List<String> includes() { return List.of(); }

    /** Whether selection must be finalized before countdown. */
    default boolean lobbyOnly() { return false; }

    default void enable(ScenarioContext context) {}
    default void disable() {}
    /** Small detached state that the scenario needs to resume a match. */
    default Map<String, String> snapshot() { return Map.of(); }

    /** Applies persisted state before gameplay resumes. */
    default void restore(Map<String, String> state) {}

    default List<Listener> listeners() { return List.of(); }
}
