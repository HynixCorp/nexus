package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.List;
import us.jcedeno.nexus.uhc.scenario.Scenario;

/** Registry of the UHC scenarios available to the host. */
public final class BuiltinScenarios {
    private BuiltinScenarios() {}

    /** Creates isolated rule instances for one session. */
    public static List<Scenario> all() {
        return List.of(
                new Absorptionless(),
                new BloodDiamonds(),
                new BloodGold(),
                new Bowless(),
                new CutClean(),
                new Diamondless(),
                new DoubleOres(),
                new Fireless(),
                new GoldenFleece(),
                new Goldless(),
                new HasteyBabies(),
                new HasteyBoys(),
                new Horseless(),
                new Ironless(),
                new Limitations(),
                new LuckyLeaves(),
                new NoClean(),
                new NoFall(),
                new RewardingLongshots(),
                new Rodless(),
                new Switcheroo(),
                new Timber(),
                new TripleOres(),
                new VanillaPlus(),
                new VeinMiner());
    }
}
