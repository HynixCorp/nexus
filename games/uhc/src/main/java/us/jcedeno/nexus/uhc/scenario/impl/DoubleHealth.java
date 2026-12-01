package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.entity.Player;

/** Players gain a second row of hearts. */
final class DoubleHealth extends PlayerBonuses {
    DoubleHealth() {
        super("doublehealth", "DoubleHealth", Material.RED_DYE, "Players gain a second row of hearts.");
    }

    @Override void refresh(Player player) { health(player, number("extra-health", 20, 1, 100)); }
}
