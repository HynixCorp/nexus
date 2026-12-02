package us.jcedeno.nexus.tntgames;

import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSettings;

/** Paper entry point for the six solo TNT Games queues. */
public final class TntGamesPlugin extends JavaPlugin {
    private TntMatch match;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        var settings = TntSettings.load(new GameSettings(api.context().settings(), getConfig()));
        api.messages().registerBundle(this);
        GameBootstrap.start(this, new GameDefinition("tntgames", "TNT Games", 2, 24, TntMode.ids()), session -> {
            var lobby = getServer().getWorlds().getFirst().getSpawnLocation();
            var arena = FloorArena.create(this, settings, session.capacity());
            match = new TntMatch(session, api, settings, arena);
            getServer().getPluginManager().registerEvents(new TntActions(match), this);
            return match.waiting();
        });
    }

    @Override
    public void onDisable() {
        if (match != null) match.close(getServer().getWorlds().getFirst().getSpawnLocation());
    }
}
