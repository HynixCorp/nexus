package us.jcedeno.nexus.bedwars;

import java.util.Arrays;
import java.util.function.Predicate;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

/** Validates payment and item capacity on a copy before committing a purchase. */
final class ShopTransaction {
    enum Result { OK, FUNDS, SPACE, LOCKED, MAXED, QUEUE_FULL }

    private ShopTransaction() {}

    static Result purchase(Inventory inventory, Material currency, int price, ItemStack reward,
                           Predicate<ItemStack> replace) {
        var contents = Arrays.stream(inventory.getStorageContents()).map(stack -> stack == null ? null : stack.clone())
            .toArray(ItemStack[]::new);
        int due = price;
        for (int slot = 0; slot < contents.length && due > 0; slot++) {
            var stack = contents[slot];
            if (stack == null || stack.getType() != currency) continue;
            int payment = Math.min(due, stack.getAmount());
            due -= payment;
            if (payment == stack.getAmount()) contents[slot] = null;
            else stack.setAmount(stack.getAmount() - payment);
        }
        if (due != 0) return Result.FUNDS;
        if (replace != null) {
            for (int slot = 0; slot < contents.length; slot++) {
                if (contents[slot] != null && replace.test(contents[slot])) contents[slot] = null;
            }
        }
        if (reward != null && !insert(contents, reward)) return Result.SPACE;
        inventory.setStorageContents(contents);
        return Result.OK;
    }

    private static boolean insert(ItemStack[] contents, ItemStack reward) {
        int maximum = reward.getMaxStackSize();
        int remaining = reward.getAmount();
        for (var stack : contents) {
            if (stack == null || !stack.isSimilar(reward)) continue;
            int count = Math.min(remaining, Math.max(0, maximum - stack.getAmount()));
            stack.setAmount(stack.getAmount() + count);
            remaining -= count;
            if (remaining == 0) return true;
        }
        for (int slot = 0; slot < contents.length; slot++) {
            if (contents[slot] != null && !contents[slot].isEmpty()) continue;
            int count = Math.min(remaining, maximum);
            contents[slot] = reward.asQuantity(count);
            remaining -= count;
            if (remaining == 0) return true;
        }
        return false;
    }
}
