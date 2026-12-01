package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.entity.EntityDamageEvent;

/** Players are immune to fire, lava and magma block damage. */
final class Fireless extends Rule {
    Fireless() {
        super("fireless", "Fireless", Material.LAVA_BUCKET, "Players are immune to fire, lava and magma block damage.");
    }

    @EventHandler(ignoreCancelled = true)
    public void protect(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player) || !playing(player)) return;
        switch (event.getCause()) {
            case FIRE, FIRE_TICK, LAVA, HOT_FLOOR, CAMPFIRE -> {
                event.setCancelled(true);
                if (flag("extinguish", true)) player.setFireTicks(0);
            }
            default -> { }
        }
    }
}
