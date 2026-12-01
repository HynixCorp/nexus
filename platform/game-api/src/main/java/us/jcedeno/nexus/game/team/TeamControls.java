package us.jcedeno.nexus.game.team;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.*;
import io.papermc.paper.event.player.AsyncChatEvent;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.util.*;
import java.util.stream.Collectors;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Scoreboard;
import us.jcedeno.nexus.game.*;
import us.jcedeno.nexus.game.participant.Participant.State;
import us.jcedeno.nexus.game.spectator.SpectatorMenu;
import us.jcedeno.nexus.proto.v1.GameState;

/** Paper commands, synchronous chat routing and per-viewer scoreboard teams for one match. */
public final class TeamControls implements Listener {
    private final GameSession game;
    private final GameMessages messages;
    private record Invite(Team team, UUID from, long expires) {}
    private final Map<UUID, Invite> invites = new HashMap<>();
    private final int inviteSeconds;
    private final Set<Scoreboard> rendered = Collections.newSetFromMap(new WeakHashMap<>());

    public TeamControls(GameSession game) {
        this.game = game;
        messages = new GameMessages(game.plugin());
        inviteSeconds = GameSettings.of(game).integer("game.invite-seconds", 60, 1, 3600);
    }

    public void install(JavaPlugin plugin) {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var team = Commands.literal("team").requires(s -> s.getSender() instanceof Player);
            team.then(Commands.literal("create").executes(c -> create(player(c))));
            team.then(Commands.literal("invite").then(Commands.argument("player", StringArgumentType.word())
                .executes(c -> invite(player(c), StringArgumentType.getString(c, "player")))));
            team.then(Commands.literal("accept").executes(c -> accept(player(c))));
            team.then(Commands.literal("leave").executes(c -> leave(player(c))));
            team.then(Commands.literal("list").executes(c -> list(player(c))));
            event.registrar().register(team.build());
            event.registrar().register(Commands.literal("tc").requires(s -> s.getSender() instanceof Player)
                .then(Commands.argument("message", StringArgumentType.greedyString()).executes(c ->
                    chat(player(c), Component.text(StringArgumentType.getString(c, "message"))))).build());
            event.registrar().register(Commands.literal("spec").requires(s -> s.getSender() instanceof Player)
                .executes(c -> {
                    var viewer = player(c);
                    if (game.spectators().isSpectator(viewer)) SpectatorMenu.open(game, viewer, 0);
                    return 1;
                }).build());
        });
        Bukkit.getScheduler().runTaskTimer(plugin, this::syncBoards, 1, 20);
    }

    private static Player player(CommandContext<CommandSourceStack> context) {
        return (Player) context.getSource().getSender();
    }

    private boolean eligible(Player player) {
        return game.participant(player.getUniqueId()).filter(p -> p.state() == State.ALIVE).isPresent();
    }

    private boolean editable(Player player) {
        if (eligible(player) && (game.state() == GameState.GAME_STATE_WAITING || game.state() == GameState.GAME_STATE_STARTING)) return true;
        reply(player, "locked");
        return false;
    }

    private int reply(Player p, String key) {
        p.sendMessage(messages.text(p, "game.team." + key));
        return 1;
    }

    private int create(Player player) {
        if (!editable(player)) return 0;
        game.teams().create(player.getUniqueId());
        return reply(player, "created");
    }

    private int invite(Player from, String target) {
        if (!editable(from)) return 0;
        Player to = Bukkit.getPlayerExact(target);
        if (to == null || !eligible(to) || from.equals(to)) return reply(from, "invalid");
        Team team = game.teams().create(from.getUniqueId());
        if (team.members().size() >= game.teams().teamSize()) return reply(from, "full");
        invites.put(to.getUniqueId(), new Invite(team, from.getUniqueId(), System.nanoTime() + inviteSeconds * 1_000_000_000L));
        to.sendMessage(messages.text(to, "game.team.invited", Placeholder.unparsed("name", from.getName())));
        return reply(from, "sent");
    }

    private int accept(Player player) {
        if (!editable(player)) return 0;
        Invite invite = invites.remove(player.getUniqueId());
        if (invite == null || System.nanoTime() - invite.expires() >= 0 || !invite.team().members().contains(invite.from()) ||
                !game.teams().join(invite.team(), player.getUniqueId())) return reply(player, "invalid");
        return reply(player, "joined");
    }

    private int leave(Player player) {
        if (!editable(player)) return 0;
        game.teams().leave(player.getUniqueId());
        return reply(player, "left");
    }

    private int list(Player player) {
        for (Team team : game.teams().teams()) {
            String names = team.members().stream().flatMap(id -> game.participant(id).stream())
                .map(p -> p.name()).sorted().collect(Collectors.joining(", "));
            player.sendMessage(Component.text(team.name() + " · " + names, team.color()));
        }
        if (game.teams().teams().isEmpty()) reply(player, "empty");
        return 1;
    }

    private int chat(Player sender, Component message) {
        var team = game.teams().teamOf(sender.getUniqueId());
        if (team.isEmpty() || game.spectators().isSpectator(sender)) return reply(sender, "unavailable");
        for (UUID id : team.get().members()) {
            Player recipient = Bukkit.getPlayer(id);
            if (recipient != null && !game.spectators().isSpectator(recipient))
                recipient.sendMessage(messages.text(recipient, "game.team.chat",
                    Placeholder.unparsed("name", sender.getName()), Placeholder.component("body", message)));
        }
        return 1;
    }

    /** Filter spectator viewers on the chat event. Team membership and delivery run on the game thread. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void route(AsyncChatEvent event) {
        Player sender = event.getPlayer();
        if (game.spectators().isSpectator(sender)) {
            event.viewers().removeIf(a -> a instanceof Player p && !game.spectators().isSpectator(p));
            return;
        }
        String text = PlainTextComponentSerializer.plainText().serialize(event.message());
        if (text.startsWith("@")) {
            event.setCancelled(true);
            Runnable deliver = () -> {
                if (sender.isOnline()) chat(sender, Component.text(text.substring(1).stripLeading()));
            };
            if (event.isAsynchronous()) Bukkit.getScheduler().runTask(game.plugin(), deliver);
            else deliver.run();
        }
    }

    private void syncBoards() {
        invites.values().removeIf(i -> System.nanoTime() - i.expires() >= 0);
        Set<Scoreboard> boards = new HashSet<>();
        Bukkit.getOnlinePlayers().forEach(player -> boards.add(player.getScoreboard()));
        for (Scoreboard board : boards) syncBoard(board);
    }

    @EventHandler public void disable(org.bukkit.event.server.PluginDisableEvent event) {
        if (event.getPlugin() != game.plugin()) return;
        for (var board : rendered) for (var row : board.getTeams())
            if (row.getName().startsWith("nxgame_")) row.unregister();
        rendered.clear();
    }

    private void syncBoard(Scoreboard board) {
        rendered.add(board);
        var active = new HashSet<String>();
        for (Team team : game.teams().teams()) {
            String id = "nxgame_" + team.id();
            active.add(id);
            var row = board.getTeam(id);
            if (row == null) {
                row = board.registerNewTeam(id);
                row.color(team.color());
                row.prefix(Component.text("[" + team.name() + "] ", team.color()));
            }
            if (row.allowFriendlyFire() != game.teams().friendlyFire()) row.setAllowFriendlyFire(game.teams().friendlyFire());
            Set<String> names = team.members().stream().flatMap(uuid -> game.participant(uuid).stream())
                .map(p -> p.name()).collect(Collectors.toSet());
            for (String old : row.getEntries()) if (!names.contains(old)) row.removeEntry(old);
            for (String name : names) if (!row.hasEntry(name)) row.addEntry(name);
        }
        for (var row : board.getTeams())
            if (row.getName().startsWith("nxgame_") && !active.contains(row.getName())) row.unregister();
    }
}
