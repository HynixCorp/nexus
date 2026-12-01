package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.entity.EntityDamageEvent;

/** Players take no fall damage. */
final class NoFall extends Rule {
    NoFall() {
        super("nofall", "NoFall", Material.FEATHER, "Players take no fall damage.");
    }

    @EventHandler(ignoreCancelled = true)
    public void fall(EntityDamageEvent event) {
        if (event.getCause() == EntityDamageEvent.DamageCause.FALL
                && event.getEntity() instanceof Player player && playing(player)) event.setCancelled(true);
    }
}
