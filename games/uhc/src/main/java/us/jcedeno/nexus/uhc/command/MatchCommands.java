package us.jcedeno.nexus.uhc.command;

import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.team.Team;
import us.jcedeno.nexus.uhc.combat.OreAlerts;
import us.jcedeno.nexus.uhc.config.Rule;
import us.jcedeno.nexus.uhc.config.UhcSettings.TeamMode;
import us.jcedeno.nexus.uhc.match.UhcMatch;
import us.jcedeno.nexus.uhc.match.UhcStage;
import us.jcedeno.nexus.uhc.ui.MatchMenus;

/** Player and host commands registered through Paper's Brigadier lifecycle. */
public final class MatchCommands {
    private final UhcMatch match;
    private final MatchMenus menus;
    private final MatchChat chat;
    private final OreAlerts alerts;
    private final Map<UUID, UUID> invites = new HashMap<>();

    /** Wires menu and command actions to the same live match. */
    public MatchCommands(UhcMatch match, MatchMenus menus, MatchChat chat, OreAlerts alerts) {
        this.match = match;
        this.menus = menus;
        this.chat = chat;
        this.alerts = alerts;
    }

    /** Registers all public UHC commands and aliases. */
    public void register(Commands commands) {
        register(commands, "host", "Open UHC host controls", (player, args) -> { requireHost(player); menus.host(player); });
        register(commands, "uhc", "View match rules", this::uhc);
        register(commands, "scenarios", "View or toggle UHC scenarios", this::scenarios);
        register(commands, "team", "Create or join a UHC team", this::team);
        register(commands, "tc", "Send or toggle team chat", this::teamChat);
        register(commands, "tl", "Share coordinates with your team", this::coordinates);
        register(commands, "kt", "Show the kill leaderboard", this::killTop);
        register(commands, "backpack", "Open your team's backpack", List.of("bp"), this::backpack);
        register(commands, "spectate", "Select a player to spectate", List.of("spec"), (player, args) -> {
            if (!match.session().spectators().isSpectator(player)) throw unavailable();
            menus.spectators(player);
        });
        register(commands, "wl", "Manage the match whitelist", this::whitelist);
        register(commands, "mod", "Toggle moderation mode", (player, args) -> {
            requireStaff(player);
            state(player, "command.mod", match.toggleModerator(player));
        });
        register(commands, "stafftp", "Teleport to a player while moderating", (player, args) -> {
            requireStaff(player);
            if (!match.moderator(player)) throw new IllegalArgumentException("Enable /mod before teleporting");
            player.teleportAsync(target(args, 0).getLocation());
        });
        register(commands, "helpop", "Ask staff for help or reply to a player", this::helpop);
        register(commands, "alerts", "Toggle staff ore alerts", (player, args) -> {
            requireStaff(player);
            state(player, "command.alerts", alerts.toggle(player));
        });
        register(commands, "freeze", "Freeze or unfreeze a player", (player, args) -> {
            requireStaff(player);
            Player target = target(args, 0);
            boolean frozen = match.toggleFreeze(target);
            match.text().send(player, "command.freeze", "target", target.getName(), "status", status(player, frozen));
            match.text().send(target, "command.frozen", "status", status(target, frozen));
        });
        register(commands, "latescatter", "Enter the match after initial scatter", this::lateScatter);
        register(commands, "revive", "Return an eliminated player with saved inventory", (player, args) -> revive(player, args, true));
        register(commands, "respawn", "Return an eliminated player with empty inventory", (player, args) -> revive(player, args, false));
    }

    private void uhc(Player player, String[] args) {
        switch (sub(args, "rules")) {
            case "rules" -> menus.rules(player, false);
            case "start" -> {
                requireHost(player);
                if (!match.requestStart()) match.text().send(player, "command.start-denied");
            }
            case "set" -> {
                requireHost(player);
                String key = arg(args, 1).toLowerCase(Locale.ROOT);
                Rule rule = Arrays.stream(Rule.values()).filter(value -> value.key().equals(key)).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("Unknown rule " + key));
                match.edit(rule, join(args, 2));
                match.text().send(player, "command.rule-saved", "rule", match.text().get(player, "rule." + key));
            }
            default -> match.text().send(player, "usage.uhc");
        }
    }

    private void scenarios(Player player, String[] args) {
        switch (sub(args, "menu")) {
            case "menu" -> menus.scenarios(player, match.host(player));
            case "list" -> {
                String enabled = match.scenarios().selection();
                match.text().send(player, "command.scenario-list", "enabled", enabled.isBlank() ? "—" : enabled,
                        "all", match.scenarios().all().stream().map(s -> s.id()).collect(Collectors.joining(", ")));
            }
            case "explain" -> {
                String id = arg(args, 1);
                var scenario = match.scenarios().find(id).orElseThrow(() -> new IllegalArgumentException("Unknown scenario " + id));
                match.text().send(player, "command.scenario-explain", "scenario", scenario.displayName(),
                        "status", status(player, match.scenarios().enabled(scenario.id())));
                scenario.description().forEach(line -> player.sendMessage(match.text().parse(line)));
            }
            case "toggle" -> {
                requireHost(player);
                if (match.stage() == UhcStage.ENDING) throw unavailable();
                String id = arg(args, 1);
                boolean enabled = match.scenarios().toggle(id);
                match.text().broadcast("command.scenario-toggled", "scenario", id, "status", status(player, enabled));
            }
            default -> match.text().send(player, "usage.scenarios");
        }
    }

    private void team(Player player, String[] args) {
        String sub = sub(args, "list");
        UUID id = player.getUniqueId();
        var teams = match.session().teams();
        if (sub.equals("list")) {
            String names = teams.teams().stream().filter(team -> teams.teamSize() > 1)
                    .map(t -> t.name() + " (" + t.members().size() + "/" + teams.teamSize() + ")")
                    .collect(Collectors.joining(", "));
            match.text().send(player, "command.team-list", "teams", names.isBlank() ? "—" : names);
            return;
        }
        if (sub.equals("chat")) {
            teamChat(player, args.length == 1 ? new String[0] : Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        if ((match.stage() != UhcStage.LOBBY && match.stage() != UhcStage.COUNTDOWN)
                || !match.session().active(id) || match.rules().teamMode() == TeamMode.FFA
                || match.rules().teamMode() == TeamMode.RANDOM) throw unavailable();
        switch (sub) {
            case "create" -> {
                if (match.rules().teamMode() != TeamMode.CHOSEN) throw unavailable();
                teamJoined(player, teams.create(id));
            }
            case "invite" -> {
                if (match.rules().teamMode() != TeamMode.CHOSEN) throw unavailable();
                Player invited = target(args, 1);
                if (player.equals(invited) || !match.session().active(invited.getUniqueId())) throw unavailable();
                Team team = teams.create(id);
                if (team.members().size() >= teams.teamSize()) throw new IllegalArgumentException("Your team is full");
                invites.put(invited.getUniqueId(), id);
                match.text().send(invited, "command.team-invited", "player", player.getName(), "team", team.name());
                match.text().send(player, "command.team-invite-sent", "player", invited.getName());
            }
            case "accept" -> {
                if (match.rules().teamMode() != TeamMode.CHOSEN) throw unavailable();
                UUID inviter = invites.remove(id);
                Team team = inviter == null ? null : teams.teamOf(inviter).orElse(null);
                if (team == null) throw new IllegalArgumentException("No current team invitation");
                if (!teams.join(team, id)) throw new IllegalArgumentException("That team is full");
                teamJoined(player, team);
            }
            case "join" -> {
                if (match.rules().teamMode() != TeamMode.RED_VS_BLUE) throw unavailable();
                Team selected = teams.teams().stream().filter(t -> t.id().equalsIgnoreCase(arg(args, 1))).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("Choose red or blue"));
                if (!teams.join(selected, id)) throw new IllegalArgumentException("That side is full");
                teamJoined(player, selected);
            }
            case "leave" -> {
                teams.leave(id);
                match.text().send(player, "command.team-left");
            }
            default -> match.text().send(player, "usage.team");
        }
    }

    private void teamJoined(Player player, Team team) { match.text().send(player, "command.team-joined", "team", team.name()); }

    private void teamChat(Player player, String[] args) {
        if (args.length == 0) state(player, "command.team-chat", chat.toggle(player));
        else chat.team(player, Component.text(String.join(" ", args)));
    }

    private void coordinates(Player player, String[] args) {
        if (!match.playing(player)) throw unavailable();
        var loc = player.getLocation();
        String coords = loc.getBlockX() + ", " + loc.getBlockY() + ", " + loc.getBlockZ();
        chat.team(player, match.text().get(player, "chat.coordinates", "coords", coords,
                "dimension", player.getWorld().getEnvironment().name().toLowerCase(Locale.ROOT)));
    }

    private void killTop(Player player, String[] args) {
        match.text().send(player, "command.killtop");
        match.session().participants().stream().filter(p -> p.kills() > 0)
                .sorted(Comparator.comparingInt(Participant::kills).reversed().thenComparing(Participant::name))
                .limit(10).forEach(p -> match.text().send(player, "command.killtop-entry", "name", p.name(), "kills", p.kills()));
    }

    private void backpack(Player player, String[] args) {
        boolean scenario = match.scenarios().enabled("backpacks");
        boolean teamRule = match.rules().enabled(Rule.BACKPACKS) && match.session().teams().teamSize() > 1;
        if (!match.playing(player) || match.frozen(player) || !(scenario || teamRule)) throw unavailable();
        Team team = match.session().teams().teamOf(player.getUniqueId()).orElseThrow(MatchCommands::unavailable);
        player.openInventory(match.backpacks().inventory(team, match.text().get(player, "menu.backpack")));
    }

    private void whitelist(Player player, String[] args) {
        requireHost(player);
        switch (sub(args, "status")) {
            case "on" -> match.whitelistOn(true);
            case "off" -> match.whitelistOn(false);
            case "add", "remove" -> {
                String id = arg(args, 1).toLowerCase(Locale.ROOT);
                if (!id.matches("[a-z0-9_]{1,16}")) {
                    try { id = UUID.fromString(id).toString(); }
                    catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("Enter a Minecraft name or UUID"); }
                }
                if (args[0].equalsIgnoreCase("add")) {
                    match.whitelist().add(id);
                } else {
                    match.whitelist().remove(id);
                    Player online = Bukkit.getPlayerExact(id);
                    if (online != null) match.whitelist().remove(online.getUniqueId().toString());
                }
            }
            case "all" -> Bukkit.getOnlinePlayers().forEach(p -> match.whitelist().add(p.getUniqueId().toString()));
            case "clear" -> match.whitelist().clear();
            case "status" -> { }
            default -> {
                match.text().send(player, "usage.whitelist");
                return;
            }
        }
        match.text().send(player, "whitelist.status", "status", status(player, match.whitelistOn()), "count", match.whitelist().size());
    }

    private void helpop(Player player, String[] args) {
        if (sub(args, "").equals("reply")) {
            requireStaff(player);
            Player target = target(args, 1);
            String msg = helpMessage(args, 2);
            match.text().send(target, "chat.helpop-reply", "staff", player.getName(), "message", msg);
            match.text().send(player, "chat.helpop-sent");
        } else {
            String msg = helpMessage(args, 0);
            Bukkit.getOnlinePlayers().stream().filter(match::staff)
                    .forEach(staff -> match.text().send(staff, "chat.helpop", "player", player.getName(), "message", msg));
            match.text().send(player, "chat.helpop-sent");
        }
    }

    private void lateScatter(Player player, String[] args) {
        boolean staff = args.length > 0;
        if (staff) requireStaff(player);
        Player target = staff ? target(args, 0) : player;
        scatterResult(player, target, match.lateScatter(target, false, false, staff));
    }

    private void revive(Player player, String[] args, boolean restore) {
        requireStaff(player);
        Player target = target(args, 0);
        if (!target.isDead()) {
            scatterResult(player, target, match.lateScatter(target, true, restore, true));
            return;
        }
        if (!match.started() || match.session().participant(target.getUniqueId())
                .filter(p -> p.state() == Participant.State.ELIMINATED).isEmpty()) {
            scatterResult(player, target, false);
            return;
        }
        target.spigot().respawn();
        Bukkit.getScheduler().runTaskLater(match.plugin(), () -> scatterResult(player, target,
                target.isOnline() && match.lateScatter(target, true, restore, true)), 2);
    }

    private void scatterResult(Player sender, Player target, boolean success) {
        if (success) match.text().send(sender, "scatter.queued", "player", target.getName());
        else match.text().send(sender, "scatter.unavailable");
    }

    private void requireHost(Player player) {
        if (!match.host(player)) throw new IllegalArgumentException("This command requires host access");
    }

    private void requireStaff(Player player) {
        if (!match.staff(player)) throw new IllegalArgumentException("This command requires staff access");
    }

    private void state(Player player, String key, boolean active) { match.text().send(player, key, "status", status(player, active)); }
    private Component status(Player player, boolean active) { return match.text().get(player, active ? "value.enabled" : "value.disabled"); }

    private static IllegalArgumentException unavailable() { return new IllegalArgumentException("That action is unavailable in the current match"); }

    private static Player target(String[] args, int index) {
        String name = arg(args, index);
        Player player = Bukkit.getPlayerExact(name);
        if (player == null) throw new IllegalArgumentException("Player is not online: " + name);
        return player;
    }

    private static String sub(String[] args, String fallback) {
        return args.length == 0 ? fallback : args[0].toLowerCase(Locale.ROOT);
    }

    private static String arg(String[] args, int index) {
        if (index >= args.length) throw new IllegalArgumentException("Missing command argument");
        return args[index];
    }

    private static String helpMessage(String[] args, int index) {
        String message = join(args, index);
        if (message.isBlank()) throw new IllegalArgumentException("Enter a message");
        return message;
    }

    private static String join(String[] args, int index) {
        if (index >= args.length) return "";
        return String.join(" ", Arrays.copyOfRange(args, index, args.length));
    }

    private void register(Commands commands, String name, String description, BiConsumer<Player, String[]> action) {
        register(commands, name, description, List.of(), action);
    }

    private void register(Commands commands, String name, String description, List<String> aliases,
                          BiConsumer<Player, String[]> action) {
        BasicCommand command = (source, args) -> {
            CommandSender sender = source.getSender();
            if (!(sender instanceof Player player)) {
                match.text().send(sender, "command.players-only");
                return;
            }
            try {
                action.accept(player, args);
            } catch (IllegalArgumentException failure) {
                match.text().send(player, "command.error", "reason", failure.getMessage());
            }
        };
        commands.register(name, description, aliases, command);
    }
}
