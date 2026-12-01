package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerExpChangeEvent;

/** Experience pickups are multiplied. */
final class XPHunter extends Rule {
    XPHunter() {
        super("xphunter", "XPHunter", Material.EXPERIENCE_BOTTLE, "Experience pickups are multiplied.");
    }

    @EventHandler
    public void experience(PlayerExpChangeEvent event) {
        if (playing(event.getPlayer()) && event.getAmount() > 0) {
            event.setAmount((int) Math.min(Integer.MAX_VALUE, (long) event.getAmount() * integer("multiplier", 2, 1, 10)));
        }
    }
}
