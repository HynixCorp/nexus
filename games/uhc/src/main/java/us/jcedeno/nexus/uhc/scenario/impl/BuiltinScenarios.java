package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.List;
import us.jcedeno.nexus.uhc.scenario.Scenario;

/**
 * Registry of every built-in scenario. Owned by the UHC scenarios workstream; the UHC core's
 * ScenarioManager only calls {@link #all()}.
 */
public final class BuiltinScenarios {
    private BuiltinScenarios() {}

    /** Fresh instances of all built-in scenarios (scenarios must not share state across games). */
    public static List<Scenario> all() {
        return List.of();
    }
}
