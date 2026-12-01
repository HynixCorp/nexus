package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.entity.EntityShootBowEvent;

/** Players cannot fire bows or crossbows. */
final class Bowless extends Rule {
    Bowless() {
        super("bowless", "Bowless", Material.BOW, "Players cannot fire bows or crossbows.", "rewardinglongshots", "switcheroo");
    }

    @EventHandler(ignoreCancelled = true)
    public void shoot(EntityShootBowEvent event) {
        if (event.getEntity() instanceof Player player && playing(player)
                && (flag("include-crossbows", true) || (event.getBow() != null && event.getBow().getType() == Material.BOW))) event.setCancelled(true);
    }
}
