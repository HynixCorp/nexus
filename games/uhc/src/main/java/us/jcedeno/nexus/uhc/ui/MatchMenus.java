package us.jcedeno.nexus.uhc.ui;

import java.util.List;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.core.gui.ConfirmMenu;
import us.jcedeno.nexus.core.gui.Menu;
import us.jcedeno.nexus.core.gui.MenuView;
import us.jcedeno.nexus.uhc.config.Rule;
import us.jcedeno.nexus.uhc.config.HostPresets;
import us.jcedeno.nexus.uhc.match.UhcMatch;
import us.jcedeno.nexus.uhc.match.UhcStage;
import us.jcedeno.nexus.uhc.scenario.Scenario;

/** Host and player menus built with Nexus inventories and Paper Dialog inputs. */
public final class MatchMenus {
    private static final int PAGE_SIZE = 45;
    private static final List<Rule> TEAM_RULES = List.of(Rule.TEAM_MODE, Rule.TEAM_SIZE, Rule.MIN_PLAYERS,
            Rule.MAX_PLAYERS, Rule.FRIENDLY_FIRE, Rule.BACKPACKS);
    private static final List<Rule> BORDER_RULES = List.of(Rule.BORDER_START, Rule.BORDER_SCHEDULE,
            Rule.BORDER_FINAL, Rule.BORDER_SPEED, Rule.BORDER_DAMAGE, Rule.CENTER_RADIUS);
    private static final List<Rule> TIMER_RULES = List.of(Rule.AUTO_START, Rule.COUNTDOWN, Rule.FINAL_HEAL,
            Rule.PVP, Rule.MEETUP, Rule.NETHER_CLOSE, Rule.DEATHMATCH, Rule.DEADLINE, Rule.LATE_JOIN, Rule.DQ, Rule.END_DELAY);
    private final UhcMatch match;

    /** Creates the menu entry points for this match. */
    public MatchMenus(UhcMatch match) { this.match = match; }

    /** Opens the host dashboard. */
    public void host(Player player) {
        open(player, "menu.host", 4, 20, view -> {
            var rules = match.rules();
            var text = match.text();
            var enabled = match.scenarios().selection();
            view.set(10, icon(Material.PLAYER_HEAD, text(player, "menu.teams"),
                    List.of(text.get(player, "host.team-summary", "mode", rules.value(Rule.TEAM_MODE), "size", rules.teamSize()))),
                    click -> rules(player, true, "menu.teams", TEAM_RULES, 0));
            view.set(11, icon(Material.BOOK, text(player, "menu.scenarios"), List.of(enabled.isBlank()
                    ? text(player, "value.empty") : Component.text(enabled.replace(",", ", ")))),
                    click -> scenarios(player, true));
            view.set(12, icon(Material.COMPASS, text(player, "menu.border"), List.of(text.get(player,
                    "host.border-summary", "start", rules.number(Rule.BORDER_START), "end", rules.number(Rule.BORDER_FINAL)))),
                    click -> rules(player, true, "menu.border", BORDER_RULES, 0));
            view.set(13, icon(Material.CLOCK, text(player, "menu.timers"), List.of(text.get(player, "host.timer-summary",
                    "pvp", UhcMatch.formatTime(rules.number(Rule.PVP)), "meetup", UhcMatch.formatTime(rules.number(Rule.MEETUP))))),
                    click -> rules(player, true, "menu.timers", TIMER_RULES, 0));
            view.set(14, icon(Material.IRON_DOOR, text(player, "menu.whitelist"), List.of(text.get(player,
                    "host.whitelist-summary", "status", state(player, match.whitelistOn()), "count", match.whitelist().size()))),
                    click -> whitelist(player));
            view.set(15, icon(Material.WRITABLE_BOOK, text(player, "menu.presets"), List.of()), click -> presets(player));
            view.set(16, icon(Material.COMPARATOR, text(player, "menu.edit-rules"), List.of()), click -> rules(player, true));
            view.set(29, icon(Material.SPYGLASS, text(player, "menu.mod"),
                    List.of(state(player, match.moderator(player)))), click -> {
                if (!match.staff(player)) return;
                action(player, () -> match.text().send(player, "command.mod", "status", state(player, match.toggleModerator(player))));
                view.close();
            });
            if (match.stage() == UhcStage.COUNTDOWN || match.stage() == UhcStage.PREPARING) {
                view.set(33, icon(Material.RED_CONCRETE, text(player, "menu.cancel-start"), List.of()), click -> {
                    if (match.host(player)) match.cancelStart();
                    view.refresh();
                });
            }
            var blocker = match.startBlocker();
            var lore = List.of(text.get(player, "host.roster-summary", "online", match.session().alive().size(),
                    "minimum", rules.number(Rule.MIN_PLAYERS), "max", rules.maxPlayers()),
                    text(player, blocker.orElse("host.ready")));
            var start = icon(blocker.isEmpty() ? Material.EMERALD : Material.GRAY_DYE, text(player, "menu.start"), lore);
            if (blocker.isEmpty()) view.set(31, start, click -> confirmStart(player));
            else view.set(31, start);
        });
    }

    /** Rechecks lobby readiness when the host confirms. */
    public void confirmStart(Player player) {
        if (!match.host(player)) return;
        var blocker = match.startBlocker();
        if (blocker.isPresent()) {
            match.text().send(player, blocker.orElseThrow());
            return;
        }
        var menus = match.api().menus();
        menus.open(player, new ConfirmMenu(text(player, "menu.confirm-start"), menus, match.api().messages(), host -> {
            if (match.host(host) && !match.requestStart()) {
                match.text().send(host, match.startBlocker().orElse("command.start-denied"));
            }
        }));
    }

    private void whitelist(Player player) {
        open(player, "menu.whitelist", 3, view -> {
            view.set(10, icon(Material.LEVER, text(player, "menu.whitelist"),
                    List.of(state(player, match.whitelistOn()))), click -> {
                if (match.host(player)) match.whitelistOn(!match.whitelistOn());
                view.refresh();
            });
            view.set(11, icon(Material.LIME_DYE, text(player, "menu.whitelist-add"), List.of()),
                    click -> whitelistEntry(player, true));
            view.set(12, icon(Material.RED_DYE, text(player, "menu.whitelist-remove"), List.of()),
                    click -> whitelistEntry(player, false));
            view.set(14, icon(Material.PLAYER_HEAD, text(player, "menu.whitelist-all"), List.of()), click -> {
                if (match.host(player)) match.allowOnline(true);
                view.refresh();
            });
            view.set(15, icon(Material.PAPER, text(player, "menu.whitelist-list"), List.of(
                    match.text().get(player, "host.whitelist-summary", "status", state(player, match.whitelistOn()),
                            "count", match.whitelist().size()))), click -> player.performCommand("wl list"));
            view.set(22, icon(Material.ARROW, text(player, "menu.back"), List.of()), click -> match.api().menus().back(player));
        });
    }

    private void whitelistEntry(Player player, boolean add) {
        if (!match.host(player)) return;
        var label = text(player, add ? "menu.whitelist-add" : "menu.whitelist-remove");
        player.closeInventory();
        match.api().dialogs().text(player, label, text(player, "menu.whitelist-entry"), "", 36).thenAccept(answer -> {
            if (!player.isOnline() || !match.host(player)) return;
            answer.ifPresent(value -> action(player, () -> match.allow(value, add)));
            nextTick(player, () -> whitelist(player));
        });
    }

    private void presets(Player player) {
        open(player, "menu.presets", 3, view -> {
            view.set(11, icon(Material.WRITABLE_BOOK, text(player, "menu.preset-save"), List.of()),
                    click -> presetName(player, true));
            view.set(13, icon(Material.BOOK, text(player, "menu.preset-load"), List.of()),
                    click -> presetName(player, false));
            view.set(15, icon(Material.PAPER, text(player, "menu.preset-list"), List.of()),
                    click -> player.performCommand("uhc preset list"));
            view.set(22, icon(Material.ARROW, text(player, "menu.back"), List.of()), click -> match.api().menus().back(player));
        });
    }

    private void presetName(Player player, boolean save) {
        if (!match.host(player)) return;
        var label = text(player, save ? "menu.preset-save" : "menu.preset-load");
        player.closeInventory();
        match.api().dialogs().text(player, label, text(player, "menu.preset-name"), "", 32).thenAccept(answer -> {
            if (!player.isOnline() || !match.host(player)) return;
            answer.ifPresent(value -> action(player, () -> player.performCommand(
                    "uhc preset " + (save ? "save " : "load ") + HostPresets.name(value))));
            nextTick(player, () -> presets(player));
        });
    }

    /** Opens the rules viewer or editable rule list. */
    public void rules(Player player, boolean edit) {
        rules(player, edit, edit ? "menu.edit-rules" : "menu.rules", List.of(Rule.values()), 0);
    }

    private void rules(Player player, boolean edit, String title, List<Rule> rules, int page) {
        open(player, title, 6, view -> {
            int start = page * PAGE_SIZE;
            for (int index = start; index < Math.min(rules.size(), start + PAGE_SIZE); index++) {
                Rule rule = rules.get(index);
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
                            dialog(player, rule, value, () -> rules(player, edit, title, rules, page));
                        }
                    });
                } else {
                    view.set(slot, item);
                }
            }
            pager(player, view, page, rules.size(), next -> rules(player, edit, title, rules, next));
            if (edit) view.set(48, icon(Material.ARROW, text(player, "menu.back"), List.of()),
                    click -> match.api().menus().back(player));
        });
    }

    private void dialog(Player player, Rule rule, String value, Runnable reopen) {
        var label = text(player, "rule." + rule.key());
        match.api().dialogs().text(player, label, label, value, 2048).thenAccept(answer -> {
            if (!player.isOnline() || !match.host(player)) return;
            answer.ifPresent(valueEntered -> action(player, () -> {
                match.edit(rule, valueEntered);
                match.text().send(player, "command.rule-saved", "rule", label);
            }));
            nextTick(player, reopen);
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
                if (edit && match.host(player) && match.stage() != UhcStage.ENDING
                        && (!scenario.lobbyOnly() || match.stage() == UhcStage.LOBBY)) {
                    view.set(slot, item, click -> {
                        if (match.host(player) && match.stage() != UhcStage.ENDING) {
                            action(player, () -> {
                                boolean active = match.toggleScenario(scenario.id());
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
            if (edit) view.set(48, icon(Material.ARROW, text(player, "menu.back"), List.of()),
                    click -> match.api().menus().back(player));
        });
    }

    /** Displays a read-only snapshot to a staff member in moderation mode. */
    public void inspect(Player staff, Player target) {
        var contents = target.getInventory().getContents();
        match.api().menus().open(staff, new Menu(match.text().get(staff, "menu.inspect", "player", target.getName()), 6) {
            @Override protected void render(MenuView view) {
                for (int slot = 0; slot < contents.length; slot++) {
                    ItemStack item = contents[slot];
                    if (item != null && !item.isEmpty()) view.set(slot, item.clone());
                }
                view.set(49, icon(Material.BARRIER, text(staff, "menu.close"), List.of()), click -> view.close());
            }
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
        open(player, title, rows, 0, render);
    }

    private void open(Player player, String title, int rows, int refresh, Consumer<MenuView> render) {
        match.api().menus().open(player, new Menu(text(player, title), rows) {
            @Override protected void render(MenuView view) { render.accept(view); }
            @Override public long refreshTicks() { return refresh; }
        });
    }

    private void nextTick(Player player, Runnable action) {
        match.plugin().getServer().getScheduler().runTask(match.plugin(), () -> {
            if (player.isOnline()) action.run();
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
