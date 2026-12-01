package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerFishEvent;

/** Players cannot cast a fishing rod. */
final class Rodless extends Rule {
    Rodless() {
        super("rodless", "Rodless", Material.FISHING_ROD, "Players cannot cast a fishing rod.", "gonefishing");
    }

    @EventHandler(ignoreCancelled = true)
    public void fish(PlayerFishEvent event) {
        if (playing(event.getPlayer())) event.setCancelled(true);
    }
}
