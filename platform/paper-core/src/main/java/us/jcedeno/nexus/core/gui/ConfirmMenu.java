package us.jcedeno.nexus.core.gui;

import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.core.item.ItemBuilder;
import us.jcedeno.nexus.core.text.Messages;

/** One-row confirmation with explicit confirm and back actions. */
public final class ConfirmMenu extends Menu {
    private final Messages messages;
    private final MenuService menus;
    private final Consumer<Player> confirm;

    /** Builds a confirmation in which cancel goes back to the previous menu. */
    public ConfirmMenu(Component title, MenuService menus, Messages messages, Consumer<Player> confirm) {
        super(title, 1);
        this.menus = menus;
        this.messages = messages;
        this.confirm = confirm;
    }

    @Override
    protected void render(MenuView view) {
        view.set(2, ItemBuilder.of(Material.LIME_CONCRETE)
            .name(messages.translate(view.viewer(), "nexus.menu.confirm")).build(), click -> {
                view.close();
                confirm.accept(click.player());
            });
        view.set(6, ItemBuilder.of(Material.RED_CONCRETE)
            .name(messages.translate(view.viewer(), "nexus.menu.cancel")).build(), click -> menus.back(click.player()));
    }
}
