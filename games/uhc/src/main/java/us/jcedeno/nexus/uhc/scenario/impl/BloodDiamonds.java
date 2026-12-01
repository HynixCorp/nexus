package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.Tag;

/** Mining diamond ore costs health. */
final class BloodDiamonds extends BloodOre {
    BloodDiamonds() {
        super("blooddiamonds", "BloodDiamonds", Material.DIAMOND, "Mining diamond ore costs health.", Tag.DIAMOND_ORES, "barebones", "diamondless");
    }

}
