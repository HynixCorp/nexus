package us.jcedeno.nexus.duels;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.core.scheduler.Schedulers;

/** Read-only kit preview with a click-to-swap hotbar editor. */
final class LayoutEditor implements InventoryHolder {
    private final Duels game;
    private final DuelRules.Kit kit;
    private final List<Integer> order;
    private final ItemStack[] items;
    private final Inventory inventory;
    private int selected = -1;
    private int layoutSlot;

    LayoutEditor(Duels game, Player player, DuelRules.Kit kit) {
        this.game = game;
        this.kit = kit;
        layoutSlot = game.layouts.selected(game.id(player), kit.id());
        order = new ArrayList<>(game.layouts.order(game.id(player), kit.id(), layoutSlot));
        items = kit.loadout();
        inventory = Bukkit.createInventory(this, 18, game.text.text(player, "layout-title", "kit", kit.id()));
        render(player);
    }

    void select(Player player, int slot) {
        if (game.match(player) != null) return;
        int writableSlots = game.layouts.writableSlots(player, kit.id());
        if (slot == 13 || (slot == 16 && writableSlots > 1)) {
            if (layoutSlot >= writableSlots) {
                game.text.tell(player, "layout-unavailable");
                return;
            }
            if (slot == 13) {
                Schedulers.onMain(game.plugin, game.layouts.save(player, kit.id(), layoutSlot, order), (saved, failure) -> {
                    if (player.isOnline()) game.text.tell(player, failure == null ? "layout-saved" : "layout-unsaved", "kit", kit.id());
                });
            } else {
                game.layouts.select(player, kit.id(), layoutSlot);
                game.text.tell(player, "layout-using", "slot", layoutSlot + 1);
            }
            // Bukkit forbids closing a window during InventoryClickEvent.
            game.plugin.getServer().getScheduler().runTask(game.plugin, () -> {
                if (player.getOpenInventory().getTopInventory().getHolder() == this) player.closeInventory();
            });
        } else if ((slot == 11 && layoutSlot > 0 && writableSlots > 0)
                || (slot == 15 && layoutSlot + 1 < writableSlots)) {
            layoutSlot = Math.min(writableSlots - 1, layoutSlot + (slot == 11 ? -1 : 1));
            order.clear();
            order.addAll(game.layouts.order(game.id(player), kit.id(), layoutSlot));
            selected = -1;
            render(player);
        } else if (slot >= 0 && slot < 9) {
            if (selected < 0) selected = slot;
            else {
                Collections.swap(order, selected, slot);
                selected = -1;
            }
            render(player);
        }
    }

    private void render(Player player) {
        for (int slot = 0; slot < 9; slot++) {
            ItemStack item = items[order.get(slot)];
            inventory.setItem(slot, item == null ? label(Material.GRAY_STAINED_GLASS_PANE, player, "layout-empty") : item.clone());
        }
        inventory.setItem(9, label(Material.PAPER, player, selected < 0 ? "layout-help" : "layout-selected",
            "slot", selected + 1));
        int slots = game.layouts.writableSlots(player, kit.id());
        inventory.setItem(11, layoutSlot > 0 ? label(Material.ARROW, player, "layout-previous") : null);
        inventory.setItem(12, label(Material.BOOK, player, "layout-slot", "slot", layoutSlot + 1, "count", slots));
        inventory.setItem(13, label(Material.LIME_DYE, player, "layout-save"));
        inventory.setItem(15, layoutSlot + 1 < slots ? label(Material.ARROW, player, "layout-next") : null);
        inventory.setItem(16, slots > 1 ? label(Material.ENDER_EYE, player, "layout-use") : null);
    }

    private ItemStack label(Material material, Player player, String key, Object... values) {
        var item = ItemStack.of(material);
        item.editMeta(meta -> meta.displayName(game.text.text(player, key, values)));
        return item;
    }

    @Override public Inventory getInventory() { return inventory; }
}
