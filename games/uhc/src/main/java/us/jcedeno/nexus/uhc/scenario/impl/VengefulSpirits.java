package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import us.jcedeno.nexus.uhc.combat.UhcDeathLootEvent;

/** Spawns a hostile spirit when a player or combat body is killed. */
final class VengefulSpirits extends Rule {
    VengefulSpirits() {
        super("vengefulspirits", "Vengeful Spirits", Material.GHAST_TEAR,
                "A death below the height threshold spawns a blaze. Higher deaths summon a ghast.");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void death(UhcDeathLootEvent event) {
        if (!deathInMatch(event)) return;
        var at = event.location().clone();
        var world = at.getWorld();
        boolean blaze = at.getBlockY() < integer("blaze-below-y", 50, -64, 319);
        if (!blaze) at.setY(Math.min(at.getY() + integer("ghast-height-offset", 20, 0, 40), world.getMaxHeight() - 4));
        world.spawnEntity(at, blaze ? EntityType.BLAZE : EntityType.GHAST);
    }
}
