package us.jcedeno.nexus.arcade;

import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.util.ArrayList;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;

/** Paper entry point for official and hosted Arcade matches. */
public final class ArcadePlugin extends JavaPlugin {
    private ArcadeMatch match;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        var settings = new ArcadeSettings(getConfig(), api.context().settings());
        int capacity = settings.integer("game.max-players", 2, 24);
        if (api.context().maxPlayers() > 0) {
            capacity = Math.min(capacity, api.context().maxPlayers());
        }
        int minimum = settings.integer("game.min-players", 2, capacity);
        var modes = new ArrayList<>(ArcadeSettings.Mode.ids());
        modes.addFirst(settings.mode());
        var definition = new GameDefinition("arcade", "<light_purple>Arcade", minimum, capacity,
            modes.stream().distinct().toList());
        api.messages().registerBundle(this);
        GameBootstrap.start(this, definition, session -> {
            match = new ArcadeMatch(this, session, api, settings);
            getServer().getPluginManager().registerEvents(new ArcadeEvents(match), this);
            return match.waiting();
        });
        getServer().getOnlinePlayers().forEach(match::join);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var host = Commands.literal("host")
                .requires(source -> source.getSender() instanceof Player player && match.host(player));
            host.then(Commands.literal("start").executes(context ->
                match.hostStart((Player) context.getSource().getSender())));
            host.then(Commands.literal("cancel").executes(context ->
                match.hostCancel((Player) context.getSource().getSender())));
            host.then(Commands.literal("rotation").executes(context ->
                match.describeRotation((Player) context.getSource().getSender()))
                .then(Commands.argument("games", StringArgumentType.greedyString())
                    .suggests((context, builder) -> {
                        String input = builder.getRemaining();
                        int start = input.lastIndexOf(',') + 1;
                        while (start < input.length() && input.charAt(start) == ' ') {
                            start++;
                        }
                        var next = builder.createOffset(builder.getStart() + start);
                        ArcadeSettings.Mode.ids().stream().filter(id -> id.startsWith(next.getRemainingLowerCase()))
                            .forEach(next::suggest);
                        return next.buildFuture();
                    })
                    .executes(context -> match.hostRotation((Player) context.getSource().getSender(),
                        StringArgumentType.getString(context, "games")))));
            event.registrar().register(Commands.literal("arcade").then(host).build());
        });
    }

    @Override
    public void onDisable() {
        if (match != null) {
            match.close();
        }
    }
}
