package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.event.EventHandler;
import org.bukkit.event.entity.PlayerDeathEvent;

/** Each player death is marked with a harmless lightning strike. */
final class ThunderKill extends Rule {
    ThunderKill() {
        super("thunderkill", "ThunderKill", Material.LIGHTNING_ROD, "Each player death is marked with a harmless lightning strike.");
    }

    @EventHandler(ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        if (playing(event.getEntity())) event.getEntity().getWorld().strikeLightningEffect(event.getEntity().getLocation());
    }
}
