package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.Tag;

/** Mining gold ore costs health. */
final class BloodGold extends BloodOre {
    BloodGold() {
        super("bloodgold", "BloodGold", Material.GOLD_INGOT, "Mining gold ore costs health.", type -> Tag.GOLD_ORES.isTagged(type), "barebones", "goldless");
    }
}
