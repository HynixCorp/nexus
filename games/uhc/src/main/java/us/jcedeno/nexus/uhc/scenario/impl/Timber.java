package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;

/** Fells connected logs and lets unsupported leaves decay. */
final class Timber extends ChainHarvest {
    Timber() {
        super("timber", "Timber", Material.OAK_LOG, "Fells connected logs and lets unsupported leaves decay.", true);
    }

}
