package us.jcedeno.nexus.murdermystery;

import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;

/** Paper entry point for official and player-hosted Murder Mystery. */
public final class MurderMysteryPlugin extends JavaPlugin {
    private MurderMysteryMatch match;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        var settings = MatchSettings.load(getConfig(), api.context());
        api.messages().registerBundle(this);
        var definition = new GameDefinition("murdermystery", "Murder Mystery", settings.minimum(), settings.capacity(), Mode.ids());
        GameBootstrap.start(this, definition, session -> {
            match = new MurderMysteryMatch(this, api, session, settings, new MansionArena(this, settings.mansion()));
            getServer().getPluginManager().registerEvents(new MatchEvents(match), this);
            return match.waiting();
        });
        getServer().getOnlinePlayers().forEach(match::join);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var root = Commands.literal("murdermystery").requires(source -> source.getSender() instanceof Player);
            var host = Commands.literal("host")
                .requires(source -> source.getSender() instanceof Player player && match.host(player));
            host.then(Commands.literal("start").executes(context ->
                match.hostStart((Player) context.getSource().getSender())));
            host.then(Commands.literal("cancel").executes(context ->
                match.hostCancel((Player) context.getSource().getSender())));
            root.then(host);
            event.registrar().register(root.build());
        });
    }

    @Override
    public void onDisable() {
        if (match != null) {
            match.dispose();
        }
    }
}
