package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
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
        if (!playing(event.getPlayer()) || !OreTypes.isOre(event.getBlockState().getType())) return;
        for (Item entity : event.getItems()) {
            ItemStack drop = entity.getItemStack();
            // Silk Touch blocks must never be placeable for a second multiplied harvest.
            if (drop.isEmpty() || OreTypes.isOre(drop.getType())) continue;
            var sizes = Harvest.stacks(drop.getAmount(), integer("multiplier", multiplier, 1, 8), drop.getMaxStackSize());
            drop.setAmount(sizes.getFirst());
            entity.setItemStack(drop);
            if (sizes.size() > 1) {
                // Paper permits removing drops from this event but forbids appending entities.
                var at = entity.getLocation();
                later(1, () -> {
                    if (event.isCancelled() || !event.getItems().contains(entity)) return;
                    for (int size : sizes.subList(1, sizes.size())) {
                        at.getWorld().dropItemNaturally(at, drop.asQuantity(size));
                    }
                });
            }
        }
    }
}
