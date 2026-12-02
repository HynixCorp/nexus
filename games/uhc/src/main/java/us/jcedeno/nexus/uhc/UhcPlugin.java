package us.jcedeno.nexus.uhc;

import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.uhc.combat.MatchRules;
import us.jcedeno.nexus.uhc.combat.OreAlerts;
import us.jcedeno.nexus.uhc.command.MatchChat;
import us.jcedeno.nexus.uhc.command.MatchCommands;
import us.jcedeno.nexus.uhc.config.UhcSettings;
import us.jcedeno.nexus.uhc.match.MatchPlayers;
import us.jcedeno.nexus.uhc.match.UhcMatch;
import us.jcedeno.nexus.uhc.ui.MatchHud;
import us.jcedeno.nexus.uhc.ui.MatchMenus;

/** Paper entry point for the flagship Ultra Hardcore game. */
public final class UhcPlugin extends JavaPlugin {
    private UhcMatch match;
    private MatchHud hud;

    @Override
    public void onEnable() {
        NexusApi api = NexusApi.get();
        saveDefaultConfig();
        if (!getDataFolder().toPath().resolve("presets/modern.yml").toFile().isFile()) {
            saveResource("presets/modern.yml", false);
        }
        api.messages().registerBundle(this);
        boolean official = !api.standalone() && api.context().kind() == ServerKind.SERVER_KIND_MINIGAME;
        var rules = UhcSettings.load(getConfig(), api.context().settings(), api.context().maxPlayers(), official,
                getLogger()::warning);
        match = new UhcMatch(this, api, rules);
        hud = new MatchHud(match);
        var alerts = new OreAlerts(match);
        var chat = new MatchChat(match);
        var menus = new MatchMenus(match);
        var commands = new MatchCommands(match, menus, chat, alerts);
        var manager = getServer().getPluginManager();
        manager.registerEvents(menus.spectatorPicker(), this);
        manager.registerEvents(new MatchPlayers(match, hud, chat), this);
        manager.registerEvents(new MatchRules(match), this);
        manager.registerEvents(match.heads(), this);
        manager.registerEvents(alerts, this);
        manager.registerEvents(chat, this);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> commands.register(event.registrar()));
        match.start();
        Bukkit.getOnlinePlayers().forEach(player -> {
            if (match.join(player)) hud.show(player);
        });
    }

    @Override
    public void onDisable() {
        if (match != null) match.api().menus().closeAll();
        if (hud != null) hud.close();
        if (match != null) match.close();
    }
}
