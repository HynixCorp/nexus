package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.entity.Item;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.inventory.ItemStack;

/** Scales the actual vanilla harvest after Fortune and CutClean have resolved. */
abstract class OreMultiplier extends Rule {
    private final int multiplier;

    OreMultiplier(String id, String name, Material icon, String summary, int multiplier, String... conflicts) {
        super(id, name, icon, summary, conflicts);
        this.multiplier = multiplier;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void drops(BlockDropItemEvent event) {
        if (!playing(event.getPlayer()) || !Tag.ORES.isTagged(event.getBlockState().getType())) return;
        for (Item entity : event.getItems()) {
            ItemStack drop = entity.getItemStack();
            // Silk Touch blocks must never be placeable for a second multiplied harvest.
            if (Tag.ORES.isTagged(drop.getType())) continue;
            var sizes = Harvest.stacks(drop.getAmount(), integer("multiplier", multiplier, 1, 8), drop.getMaxStackSize());
            drop.setAmount(sizes.getFirst());
            entity.setItemStack(drop);
            for (int size : sizes.subList(1, sizes.size())) {
                entity.getWorld().dropItemNaturally(entity.getLocation(), drop.asQuantity(size));
            }
        }
    }
}
