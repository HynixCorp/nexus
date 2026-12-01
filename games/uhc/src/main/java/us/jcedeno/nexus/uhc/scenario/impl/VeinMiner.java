package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;

/** Sneak with a pickaxe to harvest connected ore of the same type. */
final class VeinMiner extends ChainHarvest {
    VeinMiner() {
        super("veinminer", "VeinMiner", Material.IRON_PICKAXE, "Sneak with a pickaxe to harvest connected ore of the same type.", false);
    }

}
