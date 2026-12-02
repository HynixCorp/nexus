package us.jcedeno.nexus.skywars;

import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.io.File;
import java.io.IOException;
import java.util.List;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Paper entry point for a single official or player-hosted SkyWars match. */
public final class SkyWarsPlugin extends JavaPlugin {
    private SkyWarsMatch match;

    private MatchAssignments assignments;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        var settings = SkyWarsSettings.load(getConfig(), api.context().settings(), api.context().maxPlayers());
        var loot = new SkyWarsLoot(loadYaml("loot.yml"), settings.lootMode());
        var kits = new SkyWarsKits(loadYaml("kits.yml"));
        api.messages().registerBundle(this);
        getLogger().info("SkyWars arena seed " + settings.seed());
        var definition = new GameDefinition("skywars", "<aqua>SkyWars", settings.minimum(), settings.capacity(),
            List.of("solo", "doubles", "teams-4", "duos", "insane", "vault", "elytra-start"));
        GameBootstrap.start(this, definition, session -> {
            match = new SkyWarsMatch(this, session, api, settings, loot, kits);
            if (!api.standalone() && api.context().kind() == ServerKind.SERVER_KIND_MINIGAME) {
                assignments = MatchAssignments.listen(this, api.context(), session.mode(), match::assigned);
            }
            getServer().getPluginManager().registerEvents(new SkyWarsEvents(match), this);
            return match.waitingPhase();
        });
        getServer().getOnlinePlayers().forEach(match::joined);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var root = Commands.literal("skywars").requires(source -> source.getSender() instanceof Player);
            root.then(Commands.literal("kits").executes(context ->
                match.menus.openKits((Player) context.getSource().getSender())));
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
        if (assignments != null) assignments.close();
        if (match != null) {
            match.dispose();
        }
    }

    private YamlConfiguration loadYaml(String name) {
        var file = new File(getDataFolder(), name);
        if (!file.isFile()) {
            saveResource(name, false);
        }
        var yaml = new YamlConfiguration();
        try {
            yaml.load(file);
        } catch (IOException | InvalidConfigurationException error) {
            throw new IllegalStateException("Could not load " + name, error);
        }
        return yaml;
    }
}
