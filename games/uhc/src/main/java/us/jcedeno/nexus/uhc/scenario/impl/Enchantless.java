package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;

/** Enchanting tables and anvil enchantment upgrades are disabled. */
final class Enchantless extends EnchantRestriction {
    Enchantless() {
        super("enchantless", "Enchantless", Material.ENCHANTING_TABLE, "Enchanting tables and anvil enchantment upgrades are disabled.", "infiniteenchanter", "barebones");
    }

}
