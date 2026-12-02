package us.jcedeno.nexus.defusal;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.util.List;
import java.util.Map;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Hosts one Defusal match and its disposable Breakwater Depot arena. */
public final class DefusalPlugin extends JavaPlugin {
    private Breakwater arena;
    private Location lobby;
    private MatchAssignments assignments;

    @Override public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        api.messages().registerBundle(this);
        var context = api.context();
        boolean hosted = context.kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
        var rules = DefusalRules.load(getConfig(), context.settings(), context.maxPlayers(), hosted);
        lobby = getServer().getWorlds().getFirst().getSpawnLocation();
        arena = new Breakwater(this);
        var definition = new GameDefinition("defusal", "Defusal", rules.minimum(), rules.capacity(), List.of("classic"));
        GameBootstrap.start(this, definition, Map.of("classic", "teams-" + ((rules.capacity() + 1) / 2)), session -> {
            var match = new DefusalMatch(session, api, rules, arena, lobby);
            if (!api.standalone()) {
                assignments = MatchAssignments.listen(this, context, session.mode(), arrival -> {
                    if (match.pregame()) match.roster().assigned(arrival);
                });
            }
            commands(match);
            return match.waiting();
        });
    }

    @Override public void onDisable() {
        if (assignments != null) assignments.close();
        if (arena != null) arena.close(lobby);
    }

    private void commands(DefusalMatch match) {
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var buy = Commands.literal("buy").executes(context -> match.shop(player(context)));
            for (String id : DefusalGear.PRODUCTS) {
                buy.then(Commands.literal(id).executes(context -> match.buy(player(context), id)));
            }
            var host = Commands.literal("host")
                .requires(source -> source.getSender() instanceof Player player && match.host(player))
                .then(Commands.literal("start").executes(context -> match.start(player(context))))
                .then(Commands.literal("cancel").executes(context -> match.cancel(player(context))));
            event.registrar().register(Commands.literal("defusal")
                .requires(source -> source.getSender() instanceof Player)
                .then(buy)
                .then(host)
                .then(Commands.literal("reload").executes(context -> match.reload(player(context))))
                .then(Commands.literal("autospectate")
                    .then(Commands.literal("on").executes(context -> match.autoSpectate(player(context), true)))
                    .then(Commands.literal("off").executes(context -> match.autoSpectate(player(context), false))))
                .then(Commands.literal("objective").executes(context -> match.objectiveAction(player(context))))
                .then(Commands.literal("spectate").then(Commands.argument("teammate", StringArgumentType.word())
                    .executes(context -> match.spectate(player(context), StringArgumentType.getString(context, "teammate")))))
                .build());
        });
    }

    private static Player player(CommandContext<CommandSourceStack> context) {
        return (Player) context.getSource().getSender();
    }
}
