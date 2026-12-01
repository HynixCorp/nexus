package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;

/** After a kill, damage protection lasts until the killer attacks or the timer expires. */
final class NoClean extends Rule {
    NoClean() {
        super("noclean", "NoClean", Material.SHIELD, "After a kill, damage protection lasts until the killer attacks or the timer expires.");
    }

    private final Map<UUID, Long> deadlines = new HashMap<>();

    @EventHandler(ignoreCancelled = true)
    public void kill(PlayerDeathEvent event) {
        Player killer = event.getEntity().getKiller();
        if (playing(event.getEntity()) && playing(killer) && !killer.equals(event.getEntity())) {
            deadlines.put(killer.getUniqueId(), context.elapsedSeconds() + integer("seconds", 20, 1, 300));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void protect(EntityDamageEvent event) {
        if (event instanceof EntityDamageByEntityEvent attack) {
            Player attacker = attacker(attack);
            if (attacker != null && !attacker.equals(event.getEntity())) deadlines.remove(attacker.getUniqueId());
        }
        if (!(event.getEntity() instanceof Player target) || !playing(target)) return;
        Long until = deadlines.get(target.getUniqueId());
        if (until == null) return;
        if (Harvest.remaining(until, context.elapsedSeconds()) > 0) event.setCancelled(true);
        else deadlines.remove(target.getUniqueId());
    }
    @Override void stop() { deadlines.clear(); }
}
