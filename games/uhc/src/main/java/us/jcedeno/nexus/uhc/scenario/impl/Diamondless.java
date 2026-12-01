package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.Tag;

/** Diamond ores yield no items. */
final class Diamondless extends MissingOre {
    Diamondless() {
        super("diamondless", "Diamondless", Material.DIAMOND, "Diamond ores yield no items.", type -> Tag.DIAMOND_ORES.isTagged(type), "barebones", "blooddiamonds");
    }
}
