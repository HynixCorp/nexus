package us.jcedeno.nexus.kitpvp;

import static us.jcedeno.nexus.game.loot.LootTable.section;

import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.time.Clock;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.client.progression.ProgressionClient;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.status.SessionReporter;
import us.jcedeno.nexus.game.GameSettings;

/** Paper entry point for the always-open KitPvP arena. */
public final class KitPvPPlugin extends JavaPlugin {
    private ProgressionClient progression;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        api.messages().registerBundle(this);
        var config = getConfig();
        var settings = new GameSettings(api.context().settings(), config);
        var rules = KitRules.load(config, settings);
        var arena = new Arena(this, section(config, "kitpvp.arena"), rules.kits().keySet());
        var reporter = SessionReporter.start(this);
        if (!api.standalone()) progression = ProgressionClient.fromEnvironment(System.getenv());
        var match = new KitMatch(this, api, arena, rules, Clock.systemUTC(), reporter::add, progression);
        getServer().getPluginManager().registerEvents(new KitPlayerEvents(match), this);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS,
            event -> event.registrar().register("kitpvp", new KitCommands(match, progression)));
        match.start();
    }

    @Override
    public void onDisable() {
        if (progression != null) progression.close();
    }
}
