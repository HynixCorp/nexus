package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.event.EventHandler;
import org.bukkit.event.entity.PlayerDeathEvent;

/** Each fallen player drops a golden head. */
final class GoldenRetriever extends Rule {
    GoldenRetriever() {
        super("goldenretriever", "GoldenRetriever", Material.GOLDEN_APPLE, "Each fallen player drops a golden head.", "barebones");
    }

    @EventHandler(ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        if (playing(event.getEntity())) DeathLoot.head(this, event);
    }
}
