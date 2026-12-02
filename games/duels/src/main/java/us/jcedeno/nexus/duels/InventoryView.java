package us.jcedeno.nexus.duels;

import java.util.Arrays;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

final class InventoryView {
    private InventoryView() {}

    record Snapshot(String name, ItemStack[] storage, ItemStack[] armor, ItemStack offhand, double health, int potions) {
        static Snapshot take(Player player, double health) {
            var inventory = player.getInventory();
            ItemStack[] storage = copy(inventory.getStorageContents());
            ItemStack offhand = copy(inventory.getItemInOffHand());
            int potions = Arrays.stream(storage).mapToInt(Snapshot::potions).sum() + potions(offhand);
            return new Snapshot(player.getName(), storage, copy(inventory.getArmorContents()), offhand, health, potions);
        }

        private static int potions(ItemStack stack) {
            if (stack == null) return 0;
            return switch (stack.getType()) {
                case POTION, SPLASH_POTION, LINGERING_POTION -> stack.getAmount();
                default -> 0;
            };
        }

        private static ItemStack[] copy(ItemStack[] source) {
            return Arrays.stream(source).map(Snapshot::copy).toArray(ItemStack[]::new);
        }

        private static ItemStack copy(ItemStack stack) {
            return stack == null || stack.getType() == Material.AIR ? null : stack.clone();
        }

        void populate(Inventory inventory) {
            ItemStack[] contents = new ItemStack[inventory.getSize()];
            System.arraycopy(copy(storage), 0, contents, 0, 36);
            System.arraycopy(copy(armor), 0, contents, 36, 4);
            contents[40] = copy(offhand);
            inventory.setContents(contents);
        }
    }

    static final class Holder implements InventoryHolder {
        private final Inventory inventory;

        Holder(Snapshot snapshot, Player viewer, DuelText text) {
            inventory = Bukkit.createInventory(this, 45, text.text(viewer, "inventory-title", "player", snapshot.name()));
            snapshot.populate(inventory);
            var info = ItemStack.of(Material.PAPER);
            info.editMeta(meta -> meta.displayName(text.text(viewer, "inventory-info",
                "health", "%.1f".formatted(snapshot.health()), "potions", snapshot.potions())));
            inventory.setItem(44, info);
        }

        @Override public Inventory getInventory() { return inventory; }
    }
}
