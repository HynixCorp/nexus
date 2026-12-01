package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.ItemStack;

/** Adds configured rewards without replacing the vanilla death inventory. */
final class DeathLoot {
    private DeathLoot() {}
    static void add(Rule rule, PlayerDeathEvent event, Material material, String option, int fallback) {
        int count = rule.integer(option, fallback, 0, 64);
        if (count > 0) event.getDrops().add(new ItemStack(material, count));
    }
    static void head(Rule rule, PlayerDeathEvent event) {
        ItemStack head = new ItemStack(Material.GOLDEN_APPLE);
        head.editMeta(meta -> meta.displayName(rule.message("head-name", "<gold>Golden Head")));
        event.getDrops().add(head);
    }
}
