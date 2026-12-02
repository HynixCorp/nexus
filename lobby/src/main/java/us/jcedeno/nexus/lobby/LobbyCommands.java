package us.jcedeno.nexus.lobby;

import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.util.function.Consumer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** Paper Brigadier entry points for players and lobby builders. */
final class LobbyCommands {
    private static final String ADMIN = "nexus.lobby.admin";
    private final LobbyPlugin plugin;

    LobbyCommands(LobbyPlugin plugin) { this.plugin = plugin; }

    void register() {
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var accept = Commands.literal("accept").then(Commands.argument("code", StringArgumentType.word())
                .executes(context -> player(context.getSource().getSender(),
                    sender -> plugin.social.accept(sender, StringArgumentType.getString(context, "code")))));
            var add = Commands.literal("add").then(Commands.argument("game", StringArgumentType.word())
                .suggests((context, list) -> {
                    for (var game : plugin.ui.games()) if (game.id().startsWith(list.getRemaining())) list.suggest(game.id());
                    return list.buildFuture();
                }).executes(context -> player(context.getSource().getSender(), sender -> {
                    String game = StringArgumentType.getString(context, "game");
                    addNpc(sender, game, game);
                })).then(Commands.argument("id", StringArgumentType.word()).executes(context ->
                    player(context.getSource().getSender(), sender -> addNpc(sender,
                        StringArgumentType.getString(context, "game"), StringArgumentType.getString(context, "id"))))));
            var remove = Commands.literal("remove").then(Commands.argument("id", StringArgumentType.word())
                .suggests((context, list) -> {
                    var section = plugin.getConfig().getConfigurationSection("npcs");
                    if (section != null) for (String id : section.getKeys(false)) {
                        if (section.isConfigurationSection(id) && id.startsWith(list.getRemaining())) list.suggest(id);
                    }
                    return list.buildFuture();
                }).executes(context -> removeNpc(context.getSource().getSender(), StringArgumentType.getString(context, "id"))));
            var match = Commands.argument("match", StringArgumentType.word())
                .executes(context -> tournamentJoin(context, false))
                .then(Commands.literal("spectate").executes(context -> tournamentJoin(context, true)));
            var tournaments = Commands.literal("tournaments")
                .executes(context -> player(context.getSource().getSender(), plugin.tournaments::open))
                .then(Commands.literal("join").then(Commands.argument("cup", StringArgumentType.word()).then(match)));
            var command = Commands.literal("lobby").then(tournaments)
                .executes(context -> player(context.getSource().getSender(), plugin.games::home))
                .then(Commands.literal("leavequeue").executes(context -> player(context.getSource().getSender(), plugin.players::dequeue)))
                .then(Commands.literal("cancel").executes(context -> player(context.getSource().getSender(),
                    sender -> plugin.transfers.cancel(sender, true))))
                .then(Commands.literal("party").executes(context -> player(context.getSource().getSender(),
                    sender -> plugin.social.party(sender, 0))).then(accept))
                .then(Commands.literal("store").executes(context -> player(context.getSource().getSender(), plugin.store::home)))
                .then(Commands.literal("profile").executes(context -> player(context.getSource().getSender(), plugin.playerMenus::profile)))
                .then(Commands.literal("social").executes(context -> player(context.getSource().getSender(), plugin.social::home)))
                .then(Commands.literal("daily").executes(context -> player(context.getSource().getSender(), plugin.rewards::open)))
                .then(Commands.literal("wardrobe").executes(context -> player(context.getSource().getSender(), plugin::wardrobe)))
                .then(Commands.literal("parkour").executes(context -> player(context.getSource().getSender(), plugin.parkour::start))
                    .then(Commands.literal("leave").executes(context -> player(context.getSource().getSender(), p -> {
                        plugin.parkour.quit(p);
                        p.teleportAsync(plugin.world.spawn());
                    }))))
                .then(Commands.literal("setspawn").requires(source -> source.getSender().hasPermission(ADMIN))
                    .executes(context -> player(context.getSource().getSender(), this::setSpawn)))
                .then(Commands.literal("npc").requires(source -> source.getSender().hasPermission(ADMIN)).then(add).then(remove))
                .then(Commands.literal("reload").requires(source -> source.getSender().hasPermission(ADMIN)).executes(context -> {
                    plugin.reloadLobby();
                    send(context.getSource().getSender(), "admin.reloaded");
                    return 1;
                }));
            event.registrar().register(command.build(), plugin.ui.plain(plugin.getServer().getConsoleSender(), "admin.description"));
            event.registrar().register(Commands.literal("link")
                .executes(context -> player(context.getSource().getSender(), plugin.link::issue)).build(),
                plugin.ui.plain(plugin.getServer().getConsoleSender(), "link.description"));
        });
    }

    private int tournamentJoin(com.mojang.brigadier.context.CommandContext<io.papermc.paper.command.brigadier.CommandSourceStack> context,
                               boolean spectator) {
        return player(context.getSource().getSender(), sender -> plugin.tournaments.join(sender,
            StringArgumentType.getString(context, "cup"), StringArgumentType.getString(context, "match"), spectator));
    }

    private void setSpawn(Player player) {
        plugin.world.saveLocation("spawn", player.getLocation());
        plugin.saveConfig();
        plugin.world.reload();
        plugin.displays.reload();
        plugin.parkour.reload();
        plugin.preferences.watchCourse();
        send(player, "admin.spawn-set");
    }

    private void addNpc(Player player, String game, String id) {
        if (!id.matches("[a-z0-9_-]{1,48}") || plugin.ui.games().stream().noneMatch(entry -> entry.id().equals(game))) {
            send(player, "admin.npc-invalid");
            return;
        }
        String path = "npcs." + id;
        if (plugin.getConfig().isConfigurationSection(path)) {
            send(player, "admin.npc-exists", "id", id);
            return;
        }
        plugin.getConfig().set(path, null);
        plugin.world.saveLocation(path, player.getLocation());
        plugin.getConfig().set(path + ".game", game);
        plugin.saveConfig();
        plugin.displays.reload();
        send(player, "admin.npc-added", "id", id, "game", plugin.ui.gameName(game));
    }

    private int removeNpc(CommandSender sender, String id) {
        String path = "npcs." + id;
        if (!id.matches("[a-z0-9_-]{1,48}") || !plugin.getConfig().isConfigurationSection(path)) {
            send(sender, "admin.npc-missing", "id", id);
            return 0;
        }
        plugin.getConfig().set(path, false);
        plugin.saveConfig();
        plugin.displays.reload();
        send(sender, "admin.npc-removed", "id", id);
        return 1;
    }

    private int player(CommandSender sender, Consumer<Player> execute) {
        if (sender instanceof Player player) {
            execute.accept(player);
            return 1;
        }
        send(sender, "admin.players-only");
        return 0;
    }

    private void send(CommandSender sender, String key, String... args) {
        sender.sendMessage(plugin.ui.text(sender, key, args));
    }
}
