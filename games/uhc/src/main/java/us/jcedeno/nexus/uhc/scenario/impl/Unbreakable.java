package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.PlayerItemDamageEvent;

/** Equipment never loses durability. */
final class Unbreakable extends Rule {
    Unbreakable() {
        super("unbreakable", "Unbreakable", Material.ANVIL, "Equipment never loses durability.");
    }

    @EventHandler(ignoreCancelled = true)
    public void damage(PlayerItemDamageEvent event) {
        if (playing(event.getPlayer())) event.setCancelled(true);
    }
}
