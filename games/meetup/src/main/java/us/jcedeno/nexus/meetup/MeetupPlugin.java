package us.jcedeno.nexus.meetup;

import java.io.File;
import java.util.List;
import java.util.Map;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;

/** Paper entry point for one UHC Meetup session. */
public final class MeetupPlugin extends JavaPlugin {
    static final Map<String, String> TEAM_ALIASES = Map.of("teams", "teams-4");
    private static final List<String> MODES = List.of("solo", "duos", "teams", "teams-4");
    @Override
    public void onEnable() {
        saveDefaultConfig();
        var kitFile = new File(getDataFolder(), "kits.yml");
        if (!kitFile.isFile()) saveResource("kits.yml", false);
        NexusApi core = NexusApi.get();
        String mode = core.context().setting("game.mode").orElse(getConfig().getString("game.mode", MODES.getFirst()));
        if (!MODES.contains(mode)) throw new IllegalArgumentException("Unsupported Meetup game.mode: " + mode);
        MeetupSettings settings = MeetupSettings.read(getConfig(), core.context().settings());
        MeetupKits kits = new MeetupKits(YamlConfiguration.loadConfiguration(kitFile), settings);
        var definition = new GameDefinition("meetup", "<gold>UHC Meetup", settings.minimum(),
            settings.capacity(), MODES);
        core.messages().registerBundle(this);
        var arena = new MeetupArena();
        GameBootstrap.start(this, definition, TEAM_ALIASES, session -> {
            var match = new MeetupMatch(this, session, core, settings, arena, kits);
            getServer().getPluginManager().registerEvents(new MeetupRules(match), this);
            new MeetupMenus(match).register();
            return match.initial();
        });
    }
}
