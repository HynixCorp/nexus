package us.jcedeno.nexus.lobby;

import java.util.List;
import java.util.function.Consumer;
import org.bukkit.Material;
import org.bukkit.entity.Player;

/** A separate chest menu confirms potentially destructive changes. */
final class ConfirmMenu {
    private ConfirmMenu() {}

    static void open(LobbyUi ui, Player player, String key, String name, Runnable back, Consumer<LobbyUi.Screen> action) {
        ui.open(player, ui.screen(player, "confirm", back, screen -> {
            screen.tile("warning", 13, Material.TNT, ui.text(player, key, "name", name), List.of(), null);
            screen.action("cancel", 21, Material.GRAY_DYE, "confirm.keep", back);
            screen.action("confirm", 23, Material.RED_CONCRETE, "confirm.apply", () -> action.accept(screen));
        }));
    }
}
