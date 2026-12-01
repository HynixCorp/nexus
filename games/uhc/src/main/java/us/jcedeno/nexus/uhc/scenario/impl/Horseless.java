package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.entity.EntityMountEvent;

/** Players cannot ride horses or their relatives. */
final class Horseless extends Rule {
    Horseless() {
        super("horseless", "Horseless", Material.SADDLE, "Players cannot ride horses or their relatives.");
    }

    @Override void start() {
        repeat(20, () -> online(player -> {
            if (player.getVehicle() instanceof AbstractHorse) player.leaveVehicle();
        }));
    }

    @EventHandler(ignoreCancelled = true)
    public void mount(EntityMountEvent event) {
        if (event.getMount() instanceof AbstractHorse && event.getEntity() instanceof Player player && playing(player)) {
            event.setCancelled(true);
        }
    }
}
