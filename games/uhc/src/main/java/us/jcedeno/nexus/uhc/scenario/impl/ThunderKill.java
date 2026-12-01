package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.event.EventHandler;
import us.jcedeno.nexus.uhc.combat.UhcDeathLootEvent;

/** Each player death is marked with a harmless lightning strike. */
final class ThunderKill extends Rule {
    ThunderKill() {
        super("thunderkill", "ThunderKill", Material.LIGHTNING_ROD, "Each player death is marked with a harmless lightning strike.");
    }

    @EventHandler(ignoreCancelled = true)
    public void death(UhcDeathLootEvent event) {
        if (!deathInMatch(event)) return;
        var position = event.location();
        position.getWorld().strikeLightningEffect(position);
    }
}
