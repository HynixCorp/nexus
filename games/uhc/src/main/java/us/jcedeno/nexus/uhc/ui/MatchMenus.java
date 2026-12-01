package us.jcedeno.nexus.uhc.ui;

import java.util.List;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.core.gui.Menu;
import us.jcedeno.nexus.core.gui.MenuView;
import us.jcedeno.nexus.uhc.config.Rule;
import us.jcedeno.nexus.uhc.match.UhcMatch;
import us.jcedeno.nexus.uhc.match.UhcStage;
import us.jcedeno.nexus.uhc.scenario.Scenario;

/** Host and player menus built with Nexus inventories and Paper Dialog inputs. */
public final class MatchMenus {
    private static final int PAGE_SIZE = 45;
    private final UhcMatch match;

    /** Creates the menu entry points for this match. */
    public MatchMenus(UhcMatch match) { this.match = match; }

    /** Opens the host dashboard. */
    public void host(Player player) {
        open(player, "menu.host", 3, view -> {
            view.set(10, icon(Material.EMERALD, text(player, "menu.start"), List.of()), click -> {
                if (!match.host(player)) return;
                view.close();
                if (!match.requestStart()) match.text().send(player, "command.start-denied");
            });
            view.set(12, icon(Material.COMPARATOR, text(player, "menu.edit-rules"), List.of()), click -> rules(player, true));
            view.set(14, icon(Material.BOOK, text(player, "menu.scenarios"), List.of()), click -> scenarios(player, true));
            view.set(16, icon(Material.IRON_DOOR, text(player, "menu.whitelist"),
                    List.of(state(player, match.whitelistOn()))), click -> {
                if (match.host(player)) {
                    match.whitelistOn(!match.whitelistOn());
                    view.refresh();
                }
            });
            view.set(22, icon(Material.SPYGLASS, text(player, "menu.mod"), List.of()), click -> {
                if (!match.staff(player)) return;
                action(player, () -> match.text().send(player, "command.mod", "status", state(player, match.toggleModerator(player))));
                view.close();
            });
        });
    }

    /** Opens the rules viewer or editable rule list. */
    public void rules(Player player, boolean edit) { rules(player, edit, 0); }

    private void rules(Player player, boolean edit, int page) {
        Rule[] rules = Rule.values();
        open(player, edit ? "menu.edit-rules" : "menu.rules", 6, view -> {
            int start = page * PAGE_SIZE;
            for (int index = start; index < Math.min(rules.length, start + PAGE_SIZE); index++) {
                Rule rule = rules[index];
                String value = rule == Rule.SCENARIOS ? match.scenarios().selection()
                        : rule == Rule.WHITELIST ? Boolean.toString(match.whitelistOn()) : match.rules().value(rule);
                Component label = text(player, "rule." + rule.key());
                var description = List.of(value.isBlank() ? text(player, "value.empty") : Component.text(value));
                ItemStack item = icon(rule.isToggle() ? Material.LEVER : Material.PAPER, label, description);
                int slot = index - start;
                if (edit && match.host(player) && match.stage() == UhcStage.LOBBY) {
                    view.set(slot, item, click -> {
                        if (!match.host(player)) return;
                        if (rule.isToggle()) {
                            boolean current = rule == Rule.WHITELIST ? match.whitelistOn() : match.rules().enabled(rule);
                            action(player, () -> match.edit(rule, Boolean.toString(!current)));
                            view.refresh();
                        } else {
                            view.close();
                            dialog(player, rule, value, page);
                        }
                    });
                } else {
                    view.set(slot, item);
                }
            }
            pager(player, view, page, rules.length, next -> rules(player, edit, next));
        });
    }

    private void dialog(Player player, Rule rule, String value, int page) {
        var label = text(player, "rule." + rule.key());
        match.api().dialogs().text(player, label, label, value, 2048).thenAccept(answer -> {
            if (!player.isOnline() || !match.host(player) || answer.isEmpty()) return;
            action(player, () -> {
                match.edit(rule, answer.orElseThrow());
                match.text().send(player, "command.rule-saved", "rule", label);
            });
            org.bukkit.Bukkit.getScheduler().runTask(match.plugin(), () -> {
                if (player.isOnline()) rules(player, true, page);
            });
        }).exceptionally(failure -> {
            match.plugin().getLogger().warning("UHC rule dialog failed: " + failure.getMessage());
            return null;
        });
    }

    /** Opens scenarios with explanations and host-only toggles. */
    public void scenarios(Player player, boolean edit) { scenarios(player, edit, 0); }

    private void scenarios(Player player, boolean edit, int page) {
        List<Scenario> all = List.copyOf(match.scenarios().all());
        open(player, "menu.scenarios", 6, view -> {
            int start = page * PAGE_SIZE;
            for (int index = start; index < Math.min(all.size(), start + PAGE_SIZE); index++) {
                Scenario scenario = all.get(index);
                var lore = new java.util.ArrayList<>(scenario.description().stream().map(match.text()::parse).toList());
                lore.add(state(player, match.scenarios().enabled(scenario.id())));
                ItemStack item = icon(scenario.icon(), Component.text(scenario.displayName()), lore);
                int slot = index - start;
                if (edit && match.host(player) && match.stage() != UhcStage.ENDING) {
                    view.set(slot, item, click -> {
                        if (match.host(player) && match.stage() != UhcStage.ENDING) {
                            action(player, () -> {
                                boolean active = match.scenarios().toggle(scenario.id());
                                match.text().broadcast("command.scenario-toggled", "scenario", scenario.displayName(), "status", state(player, active));
                            });
                        }
                        view.refresh();
                    });
                } else {
                    view.set(slot, item);
                }
            }
            pager(player, view, page, all.size(), next -> scenarios(player, edit, next));
        });
    }

    /** Opens the live-player spectator teleport menu. */
    public void spectators(Player player) { spectators(player, 0); }

    private void spectators(Player player, int page) {
        var players = match.session().alive().stream().flatMap(p -> p.player().stream()).filter(match::playing).toList();
        open(player, "menu.spectate", 6, view -> {
            int start = page * PAGE_SIZE;
            for (int index = start; index < Math.min(players.size(), start + PAGE_SIZE); index++) {
                Player target = players.get(index);
                view.set(index - start, icon(Material.PLAYER_HEAD, Component.text(target.getName()), List.of()), click -> {
                    if (match.session().spectators().isSpectator(player) && target.isOnline() && match.playing(target)) {
                        view.close();
                        player.teleportAsync(target.getLocation());
                    }
                });
            }
            pager(player, view, page, players.size(), next -> spectators(player, next));
        });
    }

    private void pager(Player player, MenuView view, int page, int count, java.util.function.IntConsumer select) {
        if (page > 0) view.set(45, icon(Material.ARROW, text(player, "menu.previous"), List.of()), click -> select.accept(page - 1));
        if ((page + 1) * PAGE_SIZE < count) {
            view.set(53, icon(Material.ARROW, text(player, "menu.next"), List.of()), click -> select.accept(page + 1));
        }
        view.set(49, icon(Material.BARRIER, text(player, "menu.close"), List.of()), click -> view.close());
    }

    private void open(Player player, String title, int rows, Consumer<MenuView> render) {
        match.api().menus().open(player, new Menu(text(player, title), rows) {
            @Override protected void render(MenuView view) { render.accept(view); }
        });
    }

    private void action(Player player, Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException failure) {
            match.text().send(player, "command.error", "reason", failure.getMessage());
        }
    }

    private Component text(Player player, String key) { return match.text().get(player, key); }
    private Component state(Player player, boolean active) { return text(player, active ? "value.enabled" : "value.disabled"); }

    private static ItemStack icon(Material material, Component name, List<Component> lore) {
        ItemStack item = ItemStack.of(material);
        item.editMeta(meta -> {
            meta.customName(name.decoration(TextDecoration.ITALIC, false));
            meta.lore(lore.stream().map(line -> line.decoration(TextDecoration.ITALIC, false)).toList());
        });
        return item;
    }
}
