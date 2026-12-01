package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.bukkit.Material;
import org.bukkit.entity.Entity;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.event.EventHandler;
import org.bukkit.event.entity.EntityRemoveEvent;
import us.jcedeno.nexus.uhc.combat.UhcDeathLootEvent;

/** Player kills prime TNT at the victim’s feet. */
final class Bomberman extends Rule {
    Bomberman() {
        super("bomberman", "Bomberman", Material.TNT, "Player kills prime TNT at the victim\u2019s feet.", "timebomb");
    }

    private final Set<TNTPrimed> explosives = new HashSet<>();

    @EventHandler(ignoreCancelled = true)
    public void kill(UhcDeathLootEvent event) {
        if (!deathInMatch(event) || event.killer().isEmpty()) return;
        var location = event.location();
        var killer = event.killer().orElseThrow().player().filter(this::playing);
        TNTPrimed tnt = location.getWorld().spawn(location, TNTPrimed.class, entity -> {
            killer.ifPresent(entity::setSource);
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
