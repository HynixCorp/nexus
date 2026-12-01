package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.Tag;

/** Iron ores yield no items. */
final class Ironless extends MissingOre {
    Ironless() {
        super("ironless", "Ironless", Material.IRON_INGOT, "Iron ores yield no items.", type -> Tag.IRON_ORES.isTagged(type));
    }
}
