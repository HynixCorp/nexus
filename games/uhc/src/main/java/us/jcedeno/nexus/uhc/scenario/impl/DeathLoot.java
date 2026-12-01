package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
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
        // Use the registered UHC recipe result so healing, consumption and stats match crafted heads.
        var recipe = Bukkit.getRecipe(new NamespacedKey(rule.context.plugin(), "golden_head"));
        ItemStack head = recipe == null ? new ItemStack(Material.GOLDEN_APPLE) : recipe.getResult().clone();
        if (recipe == null) head.editMeta(meta -> meta.customName(rule.message("head-name", "<gold>Golden Head")));
        event.getDrops().add(head);
    }
}
