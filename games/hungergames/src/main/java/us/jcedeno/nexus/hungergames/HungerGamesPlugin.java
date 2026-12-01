package us.jcedeno.nexus.hungergames;

import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.io.File;
import java.util.List;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;

/** Entry point for one ephemeral solo or duos Survival Games match. */
public final class HungerGamesPlugin extends JavaPlugin {
    private Match match;

    @Override public void onEnable() {
        saveDefaultConfig();
        if (!new File(getDataFolder(), "loot.yml").exists()) saveResource("loot.yml", false);
        var api = NexusApi.get();
        var rules = Rules.load(getConfig(), api.context().settings(), api.context().maxPlayers());
        var catalog = new LootCatalog(YamlConfiguration.loadConfiguration(new File(getDataFolder(), "loot.yml")));
        api.messages().registerBundle(this);
        getLogger().info("Hunger Games arena seed " + rules.seed());
        GameBootstrap.start(this, new GameDefinition("hungergames", "Hunger Games", rules.minimum(), rules.seats(),
            List.of("solo", "duos")), session -> {
                match = new Match(this, session, api, rules, catalog);
                getServer().getPluginManager().registerEvents(match.events, this);
                return match.phase(Match.Stage.WAITING);
            });
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS,
            event -> event.registrar().register("hg", match::command));
    }

    @Override public void onDisable() {
        if (match != null) getServer().getOnlinePlayers().forEach(match.api.sidebars()::hide);
    }
}
