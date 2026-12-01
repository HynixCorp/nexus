package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;

/** Multiplies harvested ore drops by 2. */
final class DoubleOres extends OreMultiplier {
    DoubleOres() {
        super("doubleores", "DoubleOres", Material.DIAMOND, "Multiplies harvested ore drops by 2.", 2, "tripleores");
    }

}
