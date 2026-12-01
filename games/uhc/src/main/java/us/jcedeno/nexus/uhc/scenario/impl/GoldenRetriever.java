package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.event.EventHandler;
import us.jcedeno.nexus.uhc.combat.UhcDeathLootEvent;

/** Each fallen player drops a golden head. */
final class GoldenRetriever extends Rule {
    GoldenRetriever() {
        super("goldenretriever", "GoldenRetriever", Material.GOLDEN_APPLE, "Each fallen player drops a golden head.", "barebones");
    }

    @EventHandler(ignoreCancelled = true)
    public void death(UhcDeathLootEvent event) {
        if (deathInMatch(event)) DeathLoot.head(this, event);
    }
}
