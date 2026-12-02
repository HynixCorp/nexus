package us.jcedeno.nexus.hungergames;

import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.io.File;
import java.util.List;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Entry point for one ephemeral solo or duos Survival Games match. */
public final class HungerGamesPlugin extends JavaPlugin {
    private Match match;

    private MatchAssignments assignments;

    @Override public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        var rules = Rules.load(getConfig(), api.context().settings(), api.context().maxPlayers());
        String lootResource = rules.modern() == null ? "loot.yml" : "loot-modern.yml";
        var lootFile = new File(getDataFolder(), lootResource);
        if (!lootFile.isFile()) saveResource(lootResource, false);
        var catalog = new LootCatalog(YamlConfiguration.loadConfiguration(lootFile));
        api.messages().registerBundle(this);
        getLogger().info("Hunger Games arena seed " + rules.seed());
        GameBootstrap.start(this, new GameDefinition("hungergames", "Hunger Games", rules.minimum(), rules.seats(),
            List.of("solo", "duos", "modern")), session -> {
                match = new Match(this, session, api, rules, catalog);
                if (!api.standalone() && api.context().kind() == ServerKind.SERVER_KIND_MINIGAME) {
                    assignments = MatchAssignments.listen(this, api.context(), session.mode(), match::assigned);
                }
                getServer().getPluginManager().registerEvents(match.events, this);
                return match.phase(Match.Stage.WAITING);
            });
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS,
            event -> event.registrar().register("hg", match::command));
    }

    @Override public void onDisable() {
        if (assignments != null) assignments.close();
        if (match != null) {
            match.drops.close();
            getServer().getOnlinePlayers().forEach(match.api.sidebars()::hide);
        }
    }
}
