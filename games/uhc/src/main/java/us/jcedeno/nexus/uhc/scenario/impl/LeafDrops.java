package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.Leaves;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.inventory.ItemStack;

/** Rolls once per natural leaf decay or unsheared, non-Silk Touch leaf harvest. */
abstract class LeafDrops extends Rule {
    private final Material reward;
    private final double chance;
    LeafDrops(String id, String name, Material icon, String summary, Material reward, double chance) {
        super(id, name, icon, summary);
        this.reward = reward;
        this.chance = chance;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void decay(LeavesDecayEvent event) {
        Block block = event.getBlock();
        if (inMatch(block.getWorld()) && block.getBlockData() instanceof Leaves leaves && !leaves.isPersistent()) roll(block);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void harvest(BlockDropItemEvent event) {
        if (!playing(event.getPlayer()) || !(event.getBlockState().getBlockData() instanceof Leaves leaves)
                || leaves.isPersistent()) return;
        ItemStack tool = event.getPlayer().getInventory().getItemInMainHand();
        if (tool.getType() != Material.SHEARS && !tool.containsEnchantment(Enchantment.SILK_TOUCH)) roll(event.getBlock());
    }

    private void roll(Block block) {
        if (ThreadLocalRandom.current().nextDouble() < number("apple-chance", chance, 0, 1)) {
            block.getWorld().dropItemNaturally(block.getLocation(), new ItemStack(reward));
        }
    }
}
