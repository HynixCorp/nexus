package us.jcedeno.nexus.duels;

import java.util.*;
import org.bukkit.inventory.ItemStack;

/** Stores a nine-slot permutation per player and kit. Each item still comes from the current kit. */
interface HotbarLayouts {
    default List<Integer> order(UUID player, String kit) {
        return List.of(0, 1, 2, 3, 4, 5, 6, 7, 8);
    }

    void save(UUID player, String kit, List<Integer> order);

    default ItemStack[] rearrange(UUID player, String kit, ItemStack[] original) {
        var result = original.clone();
        var order = order(player, kit);
        for (int slot = 0; slot < 9; slot++) result[slot] = original[order.get(slot)];
        return result;
    }

    final class Memory implements HotbarLayouts {
        private record Key(UUID player, String kit) {}
        private final Map<Key, List<Integer>> orders = new HashMap<>();

        @Override public List<Integer> order(UUID player, String kit) {
            return orders.getOrDefault(new Key(player, kit), HotbarLayouts.super.order(player, kit));
        }

        @Override public void save(UUID player, String kit, List<Integer> order) {
            if (order.size() != 9 || !Set.copyOf(order).equals(Set.of(0, 1, 2, 3, 4, 5, 6, 7, 8)))
                throw new IllegalArgumentException("Expected each hotbar index exactly once");
            orders.put(new Key(player, kit), List.copyOf(order));
        }
    }
}
