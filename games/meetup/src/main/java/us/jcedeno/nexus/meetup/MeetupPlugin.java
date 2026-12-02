package us.jcedeno.nexus.meetup;

import java.io.File;
import java.util.List;
import java.util.Map;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Paper entry point for one UHC Meetup session. */
public final class MeetupPlugin extends JavaPlugin {
    static final Map<String, String> TEAM_ALIASES = Map.of("teams", "teams-4");
    private static final List<String> MODES = List.of("solo", "duos", "teams", "teams-4", "modern");
    private MatchAssignments assignments;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        NexusApi core = NexusApi.get();
        String mode = core.context().setting("game.mode").orElse(getConfig().getString("game.mode", MODES.getFirst()));
        if (!MODES.contains(mode)) throw new IllegalArgumentException("Unsupported Meetup game.mode: " + mode);
        String kitSet = core.context().setting("meetup.kit-set")
            .orElse(getConfig().getString("meetup.kit-set", mode.equals("modern") ? "modern" : "classic"));
        String kitResource = switch (kitSet) {
            case "classic" -> "kits.yml";
            case "modern" -> "kits-modern.yml";
            default -> throw new IllegalArgumentException("Unknown Meetup kit set " + kitSet);
        };
        var kitFile = new File(getDataFolder(), kitResource);
        if (!kitFile.isFile()) saveResource(kitResource, false);
        MeetupSettings settings = MeetupSettings.read(getConfig(), core.context().settings());
        MeetupKits kits = new MeetupKits(YamlConfiguration.loadConfiguration(kitFile), settings);
        var definition = new GameDefinition("meetup", "<gold>UHC Meetup", settings.minimum(),
            settings.capacity(), MODES);
        core.messages().registerBundle(this);
        var arena = new MeetupArena();
        GameBootstrap.start(this, definition, TEAM_ALIASES, session -> {
            var match = new MeetupMatch(this, session, core, settings, arena, kits);
            if (!core.standalone() && core.context().kind() == ServerKind.SERVER_KIND_MINIGAME) {
                assignments = MatchAssignments.listen(this, core.context(), session.mode(), match::assigned);
            }
            getServer().getPluginManager().registerEvents(new MeetupRules(match), this);
            new MeetupMenus(match).register();
            return match.initial();
        });
    }
    @Override
    public void onDisable() {
        if (assignments != null) assignments.close();
    }
}
