package us.jcedeno.nexus.core.gui;

import org.bukkit.entity.Player;

/**
 * Chest-inventory menu framework.
 *
 * <p>Design: a {@code Menu} is a stateful view per player built from {@code MenuItem}s (icon + click
 * handler). Features: pagination ({@code PaginatedMenu}), async content loading with a loading
 * placeholder, periodic refresh, back-navigation history, click cooldowns, sound feedback, and
 * Paper Dialog based text/number/choice inputs ({@code Dialogs}). All handlers run on the main thread.
 */
public interface MenuService {
    void open(Player player, Menu menu);
    void back(Player player);
    void closeAll();
}
