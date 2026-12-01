package us.jcedeno.nexus.game.spectator;

import java.util.List;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.gui.*;
import us.jcedeno.nexus.game.*;
import us.jcedeno.nexus.game.participant.Participant;

/** Paginated spectator navigator. Revalidates both players at click time. */
public final class SpectatorMenu extends Menu {
    private final GameSession game;
    private final int page;
    private final GameMessages messages;

    private SpectatorMenu(GameSession game, Player viewer, int page, GameMessages messages) {
        super(messages.text(viewer, "game.spectate"), 6);
        this.game = game;
        this.page = page;
        this.messages = messages;
    }

    public static void open(GameSession game, Player viewer, int page) {
        var core = game.plugin().getServer().getServicesManager().load(NexusApi.class);
        if (core != null && game.spectators().isSpectator(viewer))
            core.menus().open(viewer, new SpectatorMenu(game, viewer, page, new GameMessages(game.plugin())));
    }

    private ItemStack icon(Material material, Component title) {
        var item = ItemStack.of(material);
        item.editMeta(meta -> meta.displayName(title));
        return item;
    }

    protected void render(MenuView view) {
        view.clear();
        List<Participant> targets = game.alive().stream().filter(p -> p.state() == Participant.State.ALIVE).toList();
        int current = Math.clamp(page, 0, Math.max(0, (targets.size() - 1) / 45));
        int offset = current * 45;
        Player viewer = view.viewer();
        for (int i = offset; i < Math.min(offset + 45, targets.size()); i++) {
            Participant target = targets.get(i);
            view.set(i - offset, icon(Material.PLAYER_HEAD, Component.text(target.name())), click -> {
                if (game.spectators().isSpectator(viewer) && target.state() == Participant.State.ALIVE)
                    target.player().ifPresent(player -> {
                        view.close();
                        viewer.teleportAsync(player.getLocation());
                    });
            });
        }
        if (current > 0) view.set(45, icon(Material.ARROW, messages.text(viewer, "game.previous")), c -> open(game, viewer, current - 1));
        if (offset + 45 < targets.size()) view.set(53, icon(Material.ARROW, messages.text(viewer, "game.next")), c -> open(game, viewer, current + 1));
    }
}
