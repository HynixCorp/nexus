package us.jcedeno.nexus.meetup;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component;
import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.util.List;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.core.gui.Menu;
import us.jcedeno.nexus.core.gui.MenuView;
import us.jcedeno.nexus.game.spectator.SpectatorMenu;

/** Registers the mode command and renders the voting, kit, hosting, and spectator menus. */
final class MeetupMenus {
    private final MeetupMatch match;

    MeetupMenus(MeetupMatch match) { this.match = match; }

    void register() {
        match.plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var meetup = command("meetup", this::main)
                .then(command("vote", this::vote)).then(command("kit", this::kit))
                .then(command("reroll", this::reroll)).then(command("host", this::host))
                .then(command("start", match::forceStart)).then(command("spectate", this::spectators));
            event.registrar().register(meetup.build());
        });
    }

    private LiteralArgumentBuilder<CommandSourceStack> command(String name, Consumer<Player> action) {
        return Commands.literal(name).executes(ctx -> {
            if (!(ctx.getSource().getSender() instanceof Player player)) return 0;
            action.accept(player);
            return 1;
        });
    }

    private void main(Player player) {
        if (match.session.spectators().isSpectator(player) && !match.inLobby()) {
            spectators(player);
        } else if (inLobby(player)) {
            open(player, "meetup.menu.title", 1, view -> {
                if (match.voting()) view.set(2, icon(player, Material.PAPER, "meetup.menu.vote"), click -> vote(player));
                view.set(4, icon(player, Material.IRON_CHESTPLATE, "meetup.menu.kit"), click -> kit(player));
                if (match.canConfigure(player)) {
                    view.set(6, icon(player, Material.COMPARATOR, "meetup.menu.host"), click -> host(player));
                }
            });
        }
    }

    private boolean inLobby(Player player) {
        if (match.inLobby() && match.entrant(player)) return true;
        match.send(player, "meetup.lobby-only");
        return false;
    }

    private void vote(Player player) {
        if (!inLobby(player)) return;
        if (!match.voting()) {
            match.send(player, "meetup.voting-disabled");
            return;
        }
        open(player, "meetup.menu.vote", 1, view -> {
            var options = match.ballot.options();
            int offset = (10 - options.size()) / 2;
            for (int i = 0; i < options.size(); i++) {
                Scenario option = options.get(i);
                String key = option.key();
                var item = icon(player, option.icon, key + ".name");
                item.editMeta(meta -> meta.lore(List.of(match.text(player, key + ".description"),
                    match.text(player, "meetup.vote-count", unparsed("votes", Long.toString(match.ballot.count(option)))),
                    match.text(player, option == match.ballot.voteOf(player.getUniqueId())
                        ? "meetup.vote-current" : "meetup.vote-cast"))));
                view.set(offset + i, item, click -> {
                    if (match.vote(player, option)) {
                        match.send(player, "meetup.vote-confirmed", component("scenario", match.text(player, key + ".name")));
                        view.refresh();
                    } else {
                        view.close();
                    }
                });
            }
        });
    }

    private void kit(Player player) {
        if (!inLobby(player)) return;
        open(player, "meetup.menu.kit", 5, view -> {
            var loadout = match.loadout(player, match.forcedScenario());
            for (int i = 0; i < loadout.armor().size(); i++) view.set(i, loadout.armor().get(i));
            for (int i = 0; i < loadout.items().size(); i++) view.set(i + 9, loadout.items().get(i));
            if (match.rerolls() && !match.rerolled(player)) {
                view.set(8, icon(player, Material.DROPPER, "meetup.menu.reroll"), click -> {
                    if (performReroll(player)) view.refresh();
                });
            }
        });
    }

    private void reroll(Player player) {
        if (performReroll(player)) kit(player);
    }

    private boolean performReroll(Player player) {
        if (!inLobby(player)) return false;
        boolean rerolled = match.reroll(player);
        match.send(player, rerolled ? "meetup.rerolled" : "meetup.reroll-unavailable");
        return rerolled;
    }

    private void host(Player player) {
        if (!match.canConfigure(player)) {
            match.send(player, "meetup.host.unavailable");
            return;
        }
        open(player, "meetup.menu.host", 1, view -> {
            hostOption(view, player, 0, icon(player, Material.COMPASS, "meetup.host.border",
                unparsed("radius", Integer.toString(match.radius()))), match::cycleRadius);
            hostOption(view, player, 2, icon(player, Material.CLOCK, "meetup.host.countdown",
                unparsed("seconds", Integer.toString(match.countdown()))), match::cycleCountdown);
            hostOption(view, player, 4, icon(player, Material.DROPPER, "meetup.host.reroll",
                component("value", match.text(player, match.rerolls() ? "meetup.enabled" : "meetup.disabled"))), match::toggleRerolls);
            Scenario scenario = match.forcedScenario();
            Component choice = scenario == null ? match.text(player, match.voting() ? "meetup.menu.vote" : "meetup.disabled")
                : match.text(player, scenario.key() + ".name");
            hostOption(view, player, 6, icon(player, Material.PAPER, "meetup.host.scenario",
                component("value", choice)), match::cycleScenario);
            view.set(8, icon(player, Material.EMERALD, "meetup.host.start"), click -> {
                match.forceStart(player);
                if (!match.canConfigure(player)) view.close();
            });
        });
    }

    private void hostOption(MenuView view, Player player, int slot, ItemStack item, Runnable change) {
        view.set(slot, item, click -> {
            if (match.canConfigure(player)) {
                change.run();
                view.refresh();
            } else {
                view.close();
            }
        });
    }

    private void spectators(Player viewer) {
        if (!match.session.spectators().isSpectator(viewer) || match.inLobby()) {
            match.send(viewer, "meetup.spectator-only");
            return;
        }
        SpectatorMenu.open(match.session, viewer, 0);
    }

    private void open(Player player, String key, int rows, Consumer<MenuView> render) {
        match.core.menus().open(player, new Menu(match.text(player, key), rows) {
            @Override protected void render(MenuView view) { render.accept(view); }
        });
    }

    private ItemStack icon(Player player, Material material, String key, TagResolver... tags) {
        ItemStack item = ItemStack.of(material);
        item.editMeta(meta -> meta.displayName(match.text(player, key, tags)));
        return item;
    }
}
