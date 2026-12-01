package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.Tag;

/** Gold ores yield no items. */
final class Goldless extends MissingOre {
    Goldless() {
        super("goldless", "Goldless", Material.GOLD_INGOT, "Gold ores yield no items.", type -> Tag.GOLD_ORES.isTagged(type), "barebones", "bloodgold");
    }
}
