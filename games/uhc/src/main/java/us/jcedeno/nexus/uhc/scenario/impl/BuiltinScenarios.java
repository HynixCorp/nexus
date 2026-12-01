package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.List;
import us.jcedeno.nexus.uhc.scenario.Scenario;

/** Registry of the UHC scenarios available to the host. */
public final class BuiltinScenarios {
    private BuiltinScenarios() {}

    /** Creates isolated rule instances for one session. */
    public static List<Scenario> all() {
        return List.of(
                new BloodDiamonds(),
                new BloodGold(),
                new CutClean(),
                new Diamondless(),
                new DoubleOres(),
                new Goldless(),
                new Ironless(),
                new Limitations(),
                new TripleOres());
    }
}
