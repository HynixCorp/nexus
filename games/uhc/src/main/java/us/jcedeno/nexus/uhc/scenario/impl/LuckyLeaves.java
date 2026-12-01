package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;

/** Natural leaves can drop golden apples. */
final class LuckyLeaves extends LeafDrops {
    LuckyLeaves() {
        super("luckyleaves", "LuckyLeaves", Material.GOLDEN_APPLE, "Natural leaves can drop golden apples.", Material.GOLDEN_APPLE, 0.005);
    }

}
