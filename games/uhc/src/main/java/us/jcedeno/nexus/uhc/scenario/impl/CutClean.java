package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.inventory.ItemStack;

/** Mining drops smelted metals and animals drop cooked food. */
final class CutClean extends Rule {
    CutClean() {
        super("cutclean", "CutClean", Material.FURNACE, "Mining drops smelted metals and animals drop cooked food.");
    }

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void mine(BlockDropItemEvent event) {
        if (!playing(event.getPlayer()) || !OreTypes.isOre(event.getBlockState().getType())
                || event.getPlayer().getInventory().getItemInMainHand().containsEnchantment(Enchantment.SILK_TOUCH)) return;
        for (Item item : event.getItems()) {
            ItemStack stack = item.getItemStack();
            Material result = switch (stack.getType()) {
                case ANCIENT_DEBRIS -> Material.NETHERITE_SCRAP;
                case RAW_IRON -> Material.IRON_INGOT;
                case RAW_COPPER -> Material.COPPER_INGOT;
                case RAW_GOLD -> Material.GOLD_INGOT;
                default -> null;
            };
            if (result != null) item.setItemStack(new ItemStack(result, stack.getAmount()));
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void cook(EntityDeathEvent event) {
        if (event.getEntity() instanceof Player || !inMatch(event.getEntity().getWorld())
                || !playing(event.getEntity().getKiller()) || !flag("cook-food", true)) return;
        event.getDrops().replaceAll(stack -> switch (stack.getType()) {
            case BEEF, CHICKEN, COD, MUTTON, PORKCHOP, RABBIT, SALMON ->
                    new ItemStack(Material.valueOf("COOKED_" + stack.getType().name()), stack.getAmount());
            default -> stack;
        });
    }
}
