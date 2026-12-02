package us.jcedeno.nexus.bridge;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.client.progression.ProgressionClient;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.world.WorldReset;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Paper entry point for a single official or player-hosted Bridge match. */
public final class BridgePlugin extends JavaPlugin {
    private BridgeArena arena;
    private BridgeRatings ratings;
    private BridgeMatch match;

    @Override public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        api.messages().registerBundle(this);
        var context = api.context();
        boolean custom = context.kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
        var settings = BridgeSettings.load(getConfig(), context.settings(), context.maxPlayers(), custom,
            LocalDate.now(ZoneOffset.UTC));
        if (settings.ranked() && !api.standalone()) {
            ratings = new BridgeRatings(settings.mode(), ProgressionClient.fromEnvironment(System.getenv()));
        }
        var world = new WorldReset(this).create("bridge", new BridgeGenerator());
        arena = new BridgeArena(this, world, settings.arena(), settings.mutator() == BridgeSettings.Mutator.TRIDENT);
        var definition = new GameDefinition("bridge", "The Bridge", settings.minimum(), settings.capacity(), BridgeSettings.MODES);
        var modes = Map.of(settings.mode(), "teams-" + settings.teamSize());
        var kit = new BridgeKit(this, settings.kit());
        kit.bind(this, getServer().getServicesManager().load(PaperPreferences.class));
        GameBootstrap.start(this, definition, modes, game -> {
            match = new BridgeMatch(game, api, settings, arena, ratings, kit);
            commands(match);
            return match.waiting();
        });
        getServer().getOnlinePlayers().forEach(match::entered);
    }

    @Override public void onDisable() {
        if (ratings != null) ratings.close();
        if (arena != null) arena.close();
    }

    private void commands(BridgeMatch match) {
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var root = Commands.literal("bridge").requires(source -> source.getSender() instanceof Player);
            var host = Commands.literal("host")
                .requires(source -> source.getSender() instanceof Player player && match.host(player))
                .then(Commands.literal("start").executes(context -> match.start(player(context))))
                .then(Commands.literal("cancel").executes(context -> match.cancel(player(context))));
            var layout = Commands.literal("layout").executes(context -> match.layout(player(context), null))
                .then(Commands.literal("slot").then(Commands.argument("number", IntegerArgumentType.integer(1))
                    .executes(context -> match.selectLayout(player(context), IntegerArgumentType.getInteger(context, "number")))))
                .then(Commands.literal("reset").executes(context -> match.layout(player(context), BridgeKit.DEFAULT_LAYOUT)))
                .then(Commands.literal("set").then(Commands.argument("slots", StringArgumentType.word())
                    .executes(context -> match.layout(player(context), StringArgumentType.getString(context, "slots")))));
            event.registrar().register(root.then(host).then(layout).build());
        });
    }

    private static Player player(CommandContext<CommandSourceStack> context) {
        return (Player) context.getSource().getSender();
    }
}
