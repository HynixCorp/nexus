package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityDamageByEntityEvent;

/** Distant arrow hits heal the shooter. */
final class RewardingLongshots extends Rule {
    RewardingLongshots() {
        super("rewardinglongshots", "RewardingLongshots", Material.ARROW, "Distant arrow hits heal the shooter.", "bowless");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void shot(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof AbstractArrow arrow) || !(event.getEntity() instanceof Player target)) return;
        Player shooter = attacker(event);
        Location origin = arrow.getOrigin();
        double distance = number("minimum-distance", 50, 1, 512);
        if (playing(shooter) && playing(target) && !target.equals(shooter) && context.pvpEnabled()
                && event.getFinalDamage() > 0 && origin != null && origin.getWorld() == target.getWorld()
                && origin.distanceSquared(target.getLocation()) >= distance * distance) {
            shooter.heal(number("heal", 2, 0, 20));
        }
    }
}
