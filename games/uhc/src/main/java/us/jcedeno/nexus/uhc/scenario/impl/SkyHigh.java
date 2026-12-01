package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;

/** After a grace period, players below the required altitude take periodic damage. */
final class SkyHigh extends Rule {
    SkyHigh() {
        super("skyhigh", "SkyHigh", Material.SCAFFOLDING, "After a grace period, players below the required altitude take periodic damage.");
    }

    @Override void start() {
        repeat(20L * integer("interval-seconds", 10, 1, 300), () -> {
            if (context.elapsedSeconds() < integer("start-seconds", 1800, 0, 14400)) return;
            online(player -> {
                if (player.getLocation().getY() < integer("minimum-y", 150, -64, 320)) {
                    player.damage(number("damage", 2, 0.5, 40));
                }
            });
        });
    }
}
