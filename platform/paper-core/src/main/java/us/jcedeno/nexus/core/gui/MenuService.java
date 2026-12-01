package us.jcedeno.nexus.core.gui;

import org.bukkit.entity.Player;

/**
 * Chest-inventory menu framework.
 *
 * <p>A {@link Menu} is a stateful view for one player with item and click handlers supplied through
 * {@link MenuView}. Features: pagination ({@code PaginatedMenu}), async content loading with a loading
 * placeholder, periodic refresh, back-navigation history, click cooldowns, sound feedback, and
 * Paper Dialog based text/number/choice inputs ({@code Dialogs}). All handlers run on the main thread.
 */
public interface MenuService {
    void open(Player player, Menu menu);
    void back(Player player);
    void closeAll();
}
