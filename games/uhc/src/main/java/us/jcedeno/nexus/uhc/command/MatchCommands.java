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
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.proto.v1.StatEntry;
import us.jcedeno.nexus.uhc.config.HostPresets;
import us.jcedeno.nexus.uhc.config.InventoryFiles;
import us.jcedeno.nexus.uhc.combat.PlayerSnapshot;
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
    private InventoryFiles inventories;

    /** Wires menu and command actions to the same live match. */
    public MatchCommands(UhcMatch match, MatchMenus menus, MatchChat chat, OreAlerts alerts) {
        this.match = match;
        this.menus = menus;
        this.chat = chat;
        this.alerts = alerts;
    }

    private InventoryFiles inventories() {
        if (inventories == null) {
            inventories = new InventoryFiles(match.plugin().getDataFolder().toPath().resolve("inventories"));
        }
        return inventories;
    }

    /** Registers all public UHC commands and aliases. */
    public void register(Commands commands) {
        register(commands, "host", "Open UHC host controls", (player, args) -> { requireHost(player); menus.host(player); });
        registerSender(commands, "uhc", "View rules and manage the match", List.of(), this::uhc);
        registerSender(commands, "scenarios", "View or toggle UHC scenarios", List.of(), this::scenarios);
        register(commands, "team", "Create or join a UHC team", this::team);
        register(commands, "tc", "Send or toggle team chat", this::teamChat);
        register(commands, "tl", "Share coordinates with your team", this::coordinates);
        register(commands, "mole", "View mole allies or claim a mole kit", this::mole);
        register(commands, "mc", "Send a message to your hidden team", (player, args) ->
                match.moles().orElseThrow(MatchCommands::unavailable).chat(player, Component.text(helpMessage(args, 0))));
        register(commands, "kt", "Show the kill leaderboard", this::killTop);
        register(commands, "backpack", "Open your team's backpack", List.of("bp"), this::backpack);
        register(commands, "spectate", "Select a player to spectate", List.of("spec"), (player, args) -> {
            if (!match.session().spectators().isSpectator(player)) throw unavailable();
            if (args.length == 0) menus.spectators(player);
            else if (args[0].equalsIgnoreCase("stop")) match.spectate(player, null);
            else {
                Player observed = target(args, 0);
                if (!match.playing(observed)) throw unavailable();
                match.spectate(player, observed);
            }
        });
        registerSender(commands, "wl", "Manage the match whitelist", List.of(), this::whitelist);
        register(commands, "uhcstats", "View recorded UHC stats", this::stats);
        register(commands, "inspect", "Inspect a live participant's inventory", (player, args) -> {
            requireStaff(player);
            if (!match.moderator(player)) throw new IllegalArgumentException("Enable /mod before inspecting a player");
            Player target = target(args, 0);
            if (!match.playing(target)) throw unavailable();
            menus.inspect(player, target);
        });
        register(commands, "mod", "Toggle moderation mode", (player, args) -> {
            requireStaff(player);
            state(player, "command.mod", match.toggleModerator(player));
        });
        register(commands, "stafftp", "Teleport to a player while moderating", (player, args) -> {
            requireStaff(player);
            if (!match.moderator(player)) throw new IllegalArgumentException("Enable /mod before teleporting");
            player.teleportAsync(target(args, 0).getLocation());
        });
        register(commands, "staffnear", "Find nearby active players while moderating", this::nearby);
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

    private void uhc(CommandSender sender, String[] args) {
        switch (sub(args, "rules")) {
            case "rules" -> {
                if (sender instanceof Player player) menus.rules(player, false);
                else match.text().send(sender, "command.players-only");
            }
            case "start" -> {
                requireHost(sender);
                if (sender instanceof Player player) menus.confirmStart(player);
                else if (!match.requestStart()) match.text().send(sender, match.startBlocker().orElse("command.start-denied"));
            }
            case "cancel" -> {
                requireHost(sender);
                if (!match.cancelStart()) throw unavailable();
            }
            case "status" -> {
                requireHost(sender);
                match.text().send(sender, "host.status", "stage", match.text().get(sender, "stage." + match.stage().id()),
                        "players", match.session().alive().size(), "max", match.rules().maxPlayers(),
                        "pvp", status(sender, match.pvpEnabled()));
            }
            case "guest" -> {
                requireHost(sender);
                boolean enabled = switch (arg(args, 1).toLowerCase(Locale.ROOT)) {
                    case "add" -> true;
                    case "remove" -> false;
                    default -> throw new IllegalArgumentException("Use /uhc guest add|remove <player>");
                };
                Player guest = target(args, 2);
                match.guest(guest, enabled);
                match.text().send(sender, "host.guest", "player", guest.getName(), "status", status(sender, enabled));
                if (sender != guest) match.text().send(guest, "host.guest", "player", guest.getName(), "status", status(guest, enabled));
            }
            case "inventory" -> inventory(sender, args);
            case "forceteam" -> {
                requireHost(sender);
                if (!lobbyTeams() || match.rules().teamMode() == TeamMode.FFA) throw unavailable();
                Player moved = target(args, 1);
                if (!match.session().active(moved.getUniqueId())) throw unavailable();
                String teamId = arg(args, 2);
                if (teamId.equalsIgnoreCase("leave")) {
                    match.session().teams().leave(moved.getUniqueId());
                    match.text().send(moved, "command.team-left");
                } else if (teamId.equalsIgnoreCase("new")) {
                    if (match.rules().teamMode() == TeamMode.RED_VS_BLUE) throw unavailable();
                    match.session().teams().leave(moved.getUniqueId());
                    teamJoined(moved, match.session().teams().create(moved.getUniqueId()));
                } else {
                    Team team = match.session().teams().teams().stream().filter(t -> t.id().equalsIgnoreCase(teamId)).findFirst()
                            .orElseThrow(() -> new IllegalArgumentException("Unknown team " + teamId));
                    if (!match.session().teams().join(team, moved.getUniqueId())) throw new IllegalArgumentException("That team is full");
                    teamJoined(moved, team);
                }
                invites.remove(moved.getUniqueId());
            }
            case "debug" -> {
                requireHost(sender);
                if (args.length > 1 && args[1].equalsIgnoreCase("reset")) {
                    match.resetTimings();
                    match.text().send(sender, "host.debug-reset");
                } else {
                    match.debug(sender);
                }
            }
            case "pvp" -> {
                requireHost(sender);
                switch (sub(Arrays.copyOfRange(args, 1, args.length), "")) {
                    case "on" -> match.setPvp(true);
                    case "off" -> match.setPvp(false);
                    default -> match.text().send(sender, "usage.pvp");
                }
            }
            case "heal" -> {
                requireHost(sender);
                match.heal();
            }
            case "preset" -> {
                requireHost(sender);
                preset(sender, args);
            }
            case "set" -> {
                requireHost(sender);
                String key = arg(args, 1).toLowerCase(Locale.ROOT);
                Rule rule = Arrays.stream(Rule.values()).filter(value -> value.key().equals(key)).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("Unknown rule " + key));
                match.edit(rule, join(args, 2));
                match.text().send(sender, "command.rule-saved", "rule", match.text().get(sender, "rule." + key));
            }
            default -> match.text().send(sender, "usage.uhc");
        }
    }

    private void inventory(CommandSender sender, String[] args) {
        requireHost(sender);
        String operation = arg(args, 1).toLowerCase(Locale.ROOT);
        Player target = target(args, 2);
        if (!match.playing(target)) throw unavailable();
        String name = HostPresets.name(arg(args, 3));
        InventoryFiles inventories = inventories();
        if (operation.equals("export")) {
            String captured = PlayerSnapshot.encodeItems(target.getInventory().getContents());
            Schedulers.onMain(match.plugin(), Schedulers.async(match.plugin(), () -> {
                inventories.save(name, captured);
                return name;
            }), (saved, failure) -> {
                if (!canHost(sender)) return;
                if (failure == null) match.text().send(sender, "host.inventory-exported", "name", saved, "player", target.getName());
                else inventoryFailure(sender, failure);
            });
        } else if (operation.equals("import")) {
            Schedulers.onMain(match.plugin(), Schedulers.async(match.plugin(), () -> inventories.load(name)), (saved, failure) -> {
                if (!canHost(sender)) return;
                if (failure != null) {
                    inventoryFailure(sender, failure);
                    return;
                }
                if (!target.isOnline() || !match.playing(target)) {
                    match.text().send(sender, "command.error", "reason", "The target is no longer playing");
                    return;
                }
                try {
                    var items = PlayerSnapshot.decodeItems(saved);
                    if (items.length != target.getInventory().getSize()) throw new IllegalArgumentException("Inventory size differs");
                    target.getInventory().setContents(items);
                    match.requestCheckpoint();
                    match.text().send(sender, "host.inventory-imported", "name", name, "player", target.getName());
                } catch (RuntimeException invalid) {
                    inventoryFailure(sender, invalid);
                }
            });
        } else {
            match.text().send(sender, "usage.inventory");
        }
    }

    private void inventoryFailure(CommandSender sender, Throwable failure) {
        if (failure instanceof IllegalArgumentException invalid) {
            match.text().send(sender, "command.error", "reason", invalid.getMessage());
        } else {
            match.plugin().getLogger().log(java.util.logging.Level.WARNING, "UHC inventory operation failed", failure);
            match.text().send(sender, "host.inventory-failed");
        }
    }

    private void preset(CommandSender sender, String[] args) {
        String operation = arg(args, 1).toLowerCase(Locale.ROOT);
        if (operation.equals("list")) {
            Schedulers.onMain(match.plugin(), Schedulers.async(match.plugin(), () -> match.presets().names()), (names, failure) -> {
                if (!canHost(sender)) return;
                if (failure != null) presetFailure(sender, failure);
                else match.text().send(sender, "host.presets", "names", String.join(", ", names));
            });
            return;
        }
        if (!operation.equals("save") && !operation.equals("load")) {
            match.text().send(sender, "usage.preset");
            return;
        }
        if (match.stage() != UhcStage.LOBBY) throw unavailable();
        String name = HostPresets.name(arg(args, 2));
        if (operation.equals("save")) {
            var snapshot = match.presetSnapshot();
            Schedulers.onMain(match.plugin(), Schedulers.async(match.plugin(), () -> {
                match.presets().save(name, snapshot);
                return name;
            }), (saved, failure) -> {
                if (!canHost(sender)) return;
                if (failure != null) presetFailure(sender, failure);
                else match.text().send(sender, "host.preset-saved", "name", saved);
            });
        } else {
            Schedulers.onMain(match.plugin(), Schedulers.async(match.plugin(), () -> match.presets().load(name)), (preset, failure) -> {
                if (!canHost(sender)) return;
                if (failure != null) {
                    presetFailure(sender, failure);
                    return;
                }
                try {
                    match.applyPreset(preset);
                    match.text().send(sender, "host.preset-loaded", "name", name);
                } catch (IllegalArgumentException invalid) {
                    presetFailure(sender, invalid);
                }
            });
        }
    }

    private void presetFailure(CommandSender sender, Throwable failure) {
        if (failure instanceof IllegalArgumentException invalid) {
            match.text().send(sender, "command.error", "reason", invalid.getMessage());
        } else {
            match.plugin().getLogger().log(java.util.logging.Level.WARNING, "UHC preset operation failed", failure);
            match.text().send(sender, "host.preset-failed");
        }
    }

    private void scenarios(CommandSender sender, String[] args) {
        switch (sub(args, sender instanceof Player ? "menu" : "list")) {
            case "menu" -> {
                if (sender instanceof Player player) menus.scenarios(player, match.host(player));
                else match.text().send(sender, "command.players-only");
            }
            case "list" -> {
                String enabled = match.scenarios().selection();
                match.text().send(sender, "command.scenario-list", "enabled", enabled.isBlank() ? "—" : enabled,
                        "all", match.scenarios().all().stream().map(s -> s.id()).collect(Collectors.joining(", ")));
            }
            case "explain" -> {
                String id = arg(args, 1);
                var scenario = match.scenarios().find(id).orElseThrow(() -> new IllegalArgumentException("Unknown scenario " + id));
                match.text().send(sender, "command.scenario-explain", "scenario", scenario.displayName(),
                        "status", status(sender, match.scenarios().enabled(scenario.id())));
                scenario.description().forEach(line -> sender.sendMessage(match.text().parse(line)));
            }
            case "toggle" -> {
                requireHost(sender);
                if (match.stage() == UhcStage.ENDING) throw unavailable();
                var scenario = match.scenarios().find(arg(args, 1))
                        .orElseThrow(() -> new IllegalArgumentException("Unknown scenario " + args[1]));
                boolean enabled = match.toggleScenario(scenario.id());
                var status = status(sender, enabled);
                match.text().broadcast("command.scenario-toggled", "scenario", scenario.displayName(), "status", status);
                if (!(sender instanceof Player)) match.text().send(sender, "command.scenario-toggled",
                        "scenario", scenario.displayName(), "status", status);
            }
            default -> match.text().send(sender, "usage.scenarios");
        }
    }

    private void team(Player player, String[] args) {
        String sub = sub(args, "list");
        UUID id = player.getUniqueId();
        var teams = match.session().teams();
        if (sub.equals("list")) {
            String names = teams.teams().stream().filter(team -> teams.teamSize() > 1)
                    .map(t -> t.name() + " [" + t.id() + "] (" + t.members().size() + "/" + teams.teamSize() + ")")
                    .collect(Collectors.joining(", "));
            match.text().send(player, "command.team-list", "teams", names.isBlank() ? "—" : names);
            return;
        }
        if (sub.equals("chat")) {
            teamChat(player, args.length == 1 ? new String[0] : Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        if (!lobbyTeams()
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
                if (!teams.leads(team, id)) throw new IllegalArgumentException("Only your team leader can invite");
                if (team.members().size() >= teams.teamSize()) throw new IllegalArgumentException("Your team is full");
                invites.put(invited.getUniqueId(), id);
                match.text().send(invited, "command.team-invited", "player", player.getName(), "team", team.name());
                match.text().send(player, "command.team-invite-sent", "player", invited.getName());
            }
            case "accept" -> {
                if (match.rules().teamMode() != TeamMode.CHOSEN) throw unavailable();
                UUID inviter = invites.remove(id);
                Team team = inviter == null ? null : teams.teamOf(inviter).orElse(null);
                if (team == null || !teams.leads(team, inviter)) throw new IllegalArgumentException("No current team invitation");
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
            case "leader" -> {
                if (match.rules().teamMode() != TeamMode.CHOSEN) throw unavailable();
                Player leader = target(args, 1);
                if (!teams.transfer(id, leader.getUniqueId())) throw new IllegalArgumentException("Choose an online teammate as leader");
                invites.values().removeIf(id::equals);
                match.text().send(player, "command.team-leader", "player", leader.getName());
                if (leader != player) match.text().send(leader, "command.team-leader", "player", leader.getName());
            }
            case "leave" -> {
                teams.leave(id);
                match.text().send(player, "command.team-left");
            }
            default -> match.text().send(player, "usage.team");
        }
    }

    private boolean lobbyTeams() {
        return match.stage() == UhcStage.LOBBY || match.stage() == UhcStage.COUNTDOWN;
    }

    private void nearby(Player staff, String[] args) {
        requireStaff(staff);
        if (!match.moderator(staff)) throw unavailable();
        Player anchor = args.length == 0 ? staff : target(args, 0);
        if (!match.matchWorld(anchor.getWorld())) throw unavailable();
        var origin = anchor.getLocation();
        int radius = match.rules().number(Rule.STAFF_RADIUS);
        record Nearby(String name, double distance) {}
        String names = anchor.getWorld().getPlayers().stream().filter(match::playing)
                .filter(player -> player != anchor)
                .map(player -> new Nearby(player.getName(), player.getLocation().distanceSquared(origin)))
                .filter(player -> player.distance() <= radius * radius)
                .sorted(Comparator.comparingDouble(Nearby::distance)).limit(20)
                .map(player -> player.name() + " (" + Math.round(Math.sqrt(player.distance())) + "m)")
                .collect(Collectors.joining(", "));
        match.text().send(staff, "command.staff-near", "radius", radius, "players", names.isBlank() ? "—" : names);
    }

    private void mole(Player player, String[] args) {
        var scenario = match.moles().orElseThrow(MatchCommands::unavailable);
        switch (sub(args, "allies")) {
            case "allies" -> scenario.reveal(player);
            case "kit" -> {
                scenario.claim(player);
                match.requestCheckpoint();
            }
            default -> match.text().send(player, "usage.mole");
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

    private void whitelist(CommandSender sender, String[] args) {
        requireHost(sender);
        switch (sub(args, "status")) {
            case "on" -> match.whitelistOn(true);
            case "off" -> match.whitelistOn(false);
            case "add", "remove" -> match.allow(arg(args, 1), args[0].equalsIgnoreCase("add"));
            case "all" -> match.allowOnline(true);
            case "clear" -> match.allowOnline(false);
            case "list" -> match.text().send(sender, "whitelist.entries", "entries",
                    String.join(", ", match.whitelist().stream().sorted().toList()));
            case "status" -> { }
            default -> {
                match.text().send(sender, "usage.whitelist");
                return;
            }
        }
        match.text().send(sender, "whitelist.status", "status", status(sender, match.whitelistOn()), "count", match.whitelist().size());
    }

    private void stats(Player player, String[] args) {
        if (sub(args, "").equals("match")) {
            String who = args.length == 1 ? player.getName() : arg(args, 1);
            Participant entrant = match.session().participants().stream().filter(p -> p.name().equalsIgnoreCase(who))
                    .filter(p -> p.state() != Participant.State.SPECTATING).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("No participant by that name"));
            match.text().send(player, "stats.match", "player", entrant.name());
            for (String key : List.of("kills", "deaths", "assists", "damage_dealt", "damage_taken", "seconds_played",
                    "projectile_shots", "projectile_hits", "hostile_mob_kills", "passive_mob_kills",
                    "diamonds", "gold", "gapples_eaten", "enchanted_gapples_eaten", "heads_eaten")) {
                stat(player, key, entrant.stat(key));
            }
            return;
        }
        String name = args.length == 0 ? player.getName() : arg(args, 0);
        UUID id;
        try {
            id = UUID.fromString(name);
        } catch (IllegalArgumentException notUuid) {
            var target = Bukkit.getOfflinePlayerIfCached(name);
            if (target == null) throw new IllegalArgumentException("No cached player by that name. Use a UUID.");
            id = target.getUniqueId();
        }
        var result = match.api().controlPlane().getStats(id.toString(), "uhc");
        Schedulers.onMain(match.plugin(), result, (stats, failure) -> {
            if (!player.isOnline()) return;
            if (failure != null) {
                match.text().send(player, "stats.unavailable");
                return;
            }
            match.text().send(player, "stats.title", "player", name);
            if (stats.getStatsCount() == 0) match.text().send(player, "stats.empty");
            stats.getStatsList().stream().sorted(Comparator.comparing(StatEntry::getKey))
                    .forEach(entry -> stat(player, entry.getKey(), entry.getValue()));
        });
    }

    private void stat(Player viewer, String key, long value) {
        match.text().send(viewer, "stats.entry", "stat", key.replace('_', ' '), "value", value);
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

    private boolean canHost(CommandSender sender) {
        if (sender instanceof Player player) return player.isOnline() && match.host(player);
        return sender instanceof ConsoleCommandSender || sender instanceof RemoteConsoleCommandSender;
    }

    private void requireHost(CommandSender sender) {
        if (!canHost(sender)) throw new IllegalArgumentException("This command requires host access");
    }

    private void requireStaff(Player player) {
        if (!match.staff(player)) throw new IllegalArgumentException("This command requires staff access");
    }

    private void state(Player player, String key, boolean active) { match.text().send(player, key, "status", status(player, active)); }
    private Component status(CommandSender sender, boolean active) { return match.text().get(sender, active ? "value.enabled" : "value.disabled"); }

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
        registerSender(commands, name, description, aliases, (sender, args) -> {
            if (sender instanceof Player player) action.accept(player, args);
            else match.text().send(sender, "command.players-only");
        });
    }

    private void registerSender(Commands commands, String name, String description, List<String> aliases,
                                BiConsumer<CommandSender, String[]> action) {
        BasicCommand command = (source, args) -> {
            CommandSender sender = source.getSender();
            try {
                action.accept(sender, args);
            } catch (IllegalArgumentException failure) {
                match.text().send(sender, "command.error", "reason", failure.getMessage());
            }
        };
        commands.register(name, description, aliases, command);
    }
}
