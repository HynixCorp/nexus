package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/** Players receive a rod with Lure, Luck of the Sea and Unbreaking. */
final class GoneFishing extends StarterGear {
    GoneFishing() {
        super("gonefishing", "GoneFishing", Material.FISHING_ROD, "Players receive a rod with Lure, Luck of the Sea and Unbreaking.", "rodless");
    }

    @Override void equip(Player player) {
        ItemStack rod = new ItemStack(Material.FISHING_ROD);
        int level = integer("enchant-level", 3, 1, 3);
        rod.addEnchantment(Enchantment.LUCK_OF_THE_SEA, level);
        rod.addEnchantment(Enchantment.LURE, level);
        rod.addEnchantment(Enchantment.UNBREAKING, level);
        give(player, rod);
    }
}
