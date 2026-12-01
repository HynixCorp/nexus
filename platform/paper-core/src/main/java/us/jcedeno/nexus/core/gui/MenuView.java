package us.jcedeno.nexus.core.gui;

import java.util.function.Consumer;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.inventory.ItemStack;

/** Per-player rendering surface handed to {@link Menu#render(MenuView)}. */
public interface MenuView {
    Player viewer();
    void set(int slot, ItemStack icon, Consumer<Click> onClick);
    void set(int slot, ItemStack icon);
    void clear();
    void refresh();
    void close();

    record Click(Player player, ClickType type, int slot) {}
}
