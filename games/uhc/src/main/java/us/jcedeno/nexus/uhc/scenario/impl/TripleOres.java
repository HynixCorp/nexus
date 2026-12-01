package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;

/** Multiplies harvested ore drops by 3. */
final class TripleOres extends OreMultiplier {
    TripleOres() {
        super("tripleores", "TripleOres", Material.DIAMOND, "Multiplies harvested ore drops by 3.", 3, "doubleores");
    }

}
