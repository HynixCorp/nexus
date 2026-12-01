package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.enchantment.EnchantItemEvent;
import org.bukkit.inventory.ItemStack;

/** Players receive enchanting supplies and replenishing levels and lapis. */
final class InfiniteEnchanter extends StarterGear {
    InfiniteEnchanter() {
        super("infiniteenchanter", "InfiniteEnchanter", Material.BOOKSHELF, "Players receive enchanting supplies and replenishing levels and lapis.", "enchantless", "barebones");
    }

    @Override void equip(Player player) {
        give(player, new ItemStack(Material.BOOK, integer("books", 32, 1, 64)));
        give(player, new ItemStack(Material.BOOKSHELF, integer("bookshelves", 32, 1, 64)));
        give(player, new ItemStack(Material.ANVIL));
        give(player, new ItemStack(Material.ENCHANTING_TABLE));
        give(player, new ItemStack(Material.LAPIS_LAZULI, 64));
    }

    @Override void replenish(Player player) {
        int level = integer("minimum-level", 100, 1, 1000);
        if (player.getLevel() < level) player.setLevel(level);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void enchant(EnchantItemEvent event) {
        if (playing(event.getEnchanter())) give(event.getEnchanter(), new ItemStack(Material.LAPIS_LAZULI, event.whichButton() + 1));
    }
}
