package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.inventory.ItemStack;

/** Distant bow shots earn iron, gold and diamonds at increasing ranges. */
final class RewardingLongshots extends Rule {
    RewardingLongshots() {
        super("rewardinglongshots", "RewardingLongshots", Material.ARROW, "Distant bow shots earn iron, gold and diamonds at increasing ranges.", "bowless");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void shot(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Arrow arrow) || !(event.getEntity() instanceof Player target)) return;
        Player shooter = attacker(event);
        Location origin = arrow.getOrigin();
        if (!playing(shooter) || !playing(target) || target.equals(shooter) || !context.pvpEnabled()
                || event.getFinalDamage() <= 0 || origin == null || origin.getWorld() != target.getWorld()
                || context.session().teams().teamOf(shooter.getUniqueId())
                        .map(team -> team.members().contains(target.getUniqueId())).orElse(false)) return;
        double distance = origin.distance(target.getLocation());
        int iron = integer("iron-distance", 30, 1, 512);
        int gold = Math.max(iron, integer("gold-distance", 50, 1, 512));
        int diamond = Math.max(gold, integer("diamond-distance", 100, 1, 512));
        int jackpot = Math.max(diamond, integer("jackpot-distance", 200, 1, 1024));
        if (distance >= iron) give(shooter, new ItemStack(Material.IRON_INGOT, distance >= jackpot ? 2 : 1));
        if (distance >= gold) give(shooter, new ItemStack(Material.GOLD_INGOT, distance >= jackpot ? 3 : 1));
        if (distance >= diamond) give(shooter, new ItemStack(Material.DIAMOND, distance >= jackpot ? 5 : 1));
    }
}
