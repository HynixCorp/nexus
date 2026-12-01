package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityDamageByEntityEvent;

/** A successful arrow hit swaps the shooter and target. */
final class Switcheroo extends Rule {
    Switcheroo() {
        super("switcheroo", "Switcheroo", Material.ENDER_PEARL, "A successful arrow hit swaps the shooter and target.", "bowless");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void swap(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof AbstractArrow) || !(event.getEntity() instanceof Player target)) return;
        Player shooter = attacker(event);
        if (!playing(shooter) || !playing(target) || shooter.equals(target) || !context.pvpEnabled()
                || shooter.getWorld() != target.getWorld() || event.getFinalDamage() <= 0) return;
        Location from = shooter.getLocation();
        if (shooter.teleport(target.getLocation()) && !target.teleport(from)) shooter.teleport(from);
    }
}
