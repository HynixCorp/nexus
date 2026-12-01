package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.Tag;

/** Includes the Nether smelting ore alongside Paper's current ore registry. */
final class OreTypes {
    private OreTypes() {}
    static boolean isOre(Material type) { return type == Material.ANCIENT_DEBRIS || Tag.ORES.isTagged(type); }
}
