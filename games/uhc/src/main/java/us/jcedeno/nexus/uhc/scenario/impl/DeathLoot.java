package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import us.jcedeno.nexus.uhc.combat.UhcDeathLootEvent;
import org.bukkit.inventory.ItemStack;

/** Adds configured rewards without replacing the vanilla death inventory. */
final class DeathLoot {
    private DeathLoot() {}
    static void add(Rule rule, UhcDeathLootEvent event, Material material, String option, int fallback) {
        int count = rule.integer(option, fallback, 0, 64);
        if (count > 0) event.drops().add(new ItemStack(material, count));
    }
    static void head(Rule rule, UhcDeathLootEvent event) {
        ItemStack head = rule.context.goldenHead();
        head.editMeta(meta -> meta.customName(rule.message("head-name", "<gold>Golden Head")));
        event.drops().add(head);
    }
}
