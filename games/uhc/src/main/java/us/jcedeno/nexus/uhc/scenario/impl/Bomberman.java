package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.bukkit.Material;
import org.bukkit.block.data.type.TNT;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.event.EventHandler;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.entity.PlayerDeathEvent;

/** Player kills prime TNT at the victim’s feet. */
final class Bomberman extends Rule {
    Bomberman() {
        super("bomberman", "Bomberman", Material.TNT, "Player kills prime TNT at the victim\u2019s feet.", "timebomb");
    }

    private final Set<TNTPrimed> explosives = new HashSet<>();

    @EventHandler(ignoreCancelled = true)
    public void kill(PlayerDeathEvent event) {
        Player victim = event.getEntity();
        Player killer = victim.getKiller();
        if (!playing(victim) || !playing(killer) || killer.equals(victim)) return;
        TNTPrimed tnt = victim.getWorld().spawn(victim.getLocation(), TNTPrimed.class, entity -> {
            entity.setSource(killer);
            entity.setPersistent(false);
            entity.setFuseTicks(20 * integer("fuse-seconds", 4, 1, 60));
            entity.setYield((float) number("power", 4, 0.5, 10));
        });
        explosives.add(tnt);
    }

    @EventHandler public void removed(EntityRemoveEvent event) {
        if (event.getEntity() instanceof TNTPrimed tnt) explosives.remove(tnt);
    }

    @Override void stop() {
        List.copyOf(explosives).forEach(Entity::remove);
        explosives.clear();
    }
}
