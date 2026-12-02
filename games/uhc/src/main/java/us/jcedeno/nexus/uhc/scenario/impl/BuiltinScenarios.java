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
                new Backpacks(),
                new BareBones(),
                new BestPvE(),
                new BleedingSweets(),
                new BloodDiamonds(),
                new BloodGold(),
                new Bomberman(),
                new Bowless(),
                new CatEyes(),
                new CutClean(),
                new Diamondless(),
                new DoubleHealth(),
                new DoubleOres(),
                new Enchantless(),
                new Fireless(),
                new GoldenFleece(),
                new GoldenRetriever(),
                new Goldless(),
                new GoneFishing(),
                new HasteyBabies(),
                new HasteyBoys(),
                new Horseless(),
                new InfiniteEnchanter(),
                new Ironless(),
                new Kings(),
                new Limitations(),
                new LuckyLeaves(),
                new Moles(),
                new NineSlots(),
                new NoClean(),
                new NoFall(),
                new RewardingLongshots(),
                new Rodless(),
                new SkyHigh(),
                new Soup(),
                new Superheroes(),
                new Switcheroo(),
                new ThunderKill(),
                new Timber(),
                new Timebomb(),
                new TripleOres(),
                new UhcRun(),
                new Unbreakable(),
                new VanillaPlus(),
                new VengefulSpirits(),
                new VeinMiner(),
                new Webcage(),
                new XPHunter(),
                new WindWalker(),
                new TrialRun(),
                new CraftersBan());
    }
}
