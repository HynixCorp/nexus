package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.event.EventHandler;
import org.bukkit.event.entity.PlayerDeathEvent;

/** Fallen players drop extra diamonds, gold, books, string and arrows. */
final class BleedingSweets extends Rule {
    BleedingSweets() {
        super("bleedingsweets", "BleedingSweets", Material.SWEET_BERRIES, "Fallen players drop extra diamonds, gold, books, string and arrows.", "barebones");
    }

    @EventHandler(ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        if (!playing(event.getEntity())) return;
        DeathLoot.add(this, event, Material.DIAMOND, "diamonds", 1);
        DeathLoot.add(this, event, Material.GOLD_INGOT, "gold", 5);
        DeathLoot.add(this, event, Material.BOOK, "books", 1);
        DeathLoot.add(this, event, Material.STRING, "string", 2);
        DeathLoot.add(this, event, Material.ARROW, "arrows", 16);
    }
}
