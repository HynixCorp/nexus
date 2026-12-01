package us.jcedeno.nexus.game.kit;

import java.util.List;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.gui.*;
import us.jcedeno.nexus.game.*;

/** Pregame kit chooser. Calls the game with the player's choice; the game applies it when play begins. */
public final class KitMenu extends Menu {
    private final GameSession game;
    private final List<Kit> kits;
    private final int page;
    private final GameMessages messages;
    private final Consumer<Kit> selection;

    private KitMenu(GameSession game, Player viewer, List<Kit> kits, int page, GameMessages messages, Consumer<Kit> selection) {
        super(messages.text(viewer, "game.kits"), 6);
        this.game = game;
        this.kits = kits;
        this.page = page;
        this.messages = messages;
        this.selection = selection;
    }

    public static void open(GameSession game, Player player, KitRegistry registry, Consumer<Kit> selection) {
        var messages = new GameMessages(game.plugin());
        var menu = new KitMenu(game, player, List.copyOf(registry.all()), 0, messages, selection);
        if (menu.available(player)) NexusApi.get().menus().open(player, menu);
    }

    private boolean available(Player viewer) {
        return switch (game.state()) {
            case GAME_STATE_WAITING, GAME_STATE_STARTING -> game.participant(viewer.getUniqueId())
                .filter(p -> p.state() == us.jcedeno.nexus.game.participant.Participant.State.ALIVE).isPresent();
            default -> false;
        };
    }

    @Override protected void render(MenuView view) {
        view.clear();
        int offset = page * 45;
        for (int i = offset; i < Math.min(offset + 45, kits.size()); i++) {
            var kit = kits.get(i);
            ItemStack icon = ItemStack.of(Material.CHEST);
            icon.editMeta(meta -> meta.displayName(Component.text(kit.id())));
            view.set(i - offset, icon, click -> {
                view.close();
                if (available(click.player())) selection.accept(kit);
            });
        }
        if (page > 0) navigate(view, 45, -1, "game.previous");
        if (offset + 45 < kits.size()) navigate(view, 53, 1, "game.next");
    }

    private void navigate(MenuView view, int slot, int direction, String key) {
        var icon = ItemStack.of(Material.ARROW);
        icon.editMeta(meta -> meta.displayName(messages.text(view.viewer(), key)));
        view.set(slot, icon, click -> {
            Player player = click.player();
            if (available(player)) NexusApi.get().menus().open(player, new KitMenu(game, player, kits, page + direction, messages, selection));
        });
    }
}
