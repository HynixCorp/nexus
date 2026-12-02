package us.jcedeno.nexus.buildbattle;

import static com.mojang.brigadier.arguments.IntegerArgumentType.getInteger;
import static com.mojang.brigadier.arguments.IntegerArgumentType.integer;
import static com.mojang.brigadier.arguments.StringArgumentType.getString;
import static com.mojang.brigadier.arguments.StringArgumentType.greedyString;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSettings;

/** Paper entry point for the four Build Battle modes. */
public final class BuildBattlePlugin extends JavaPlugin {
    private BuildMatch match;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        var settings = BuildSettings.load(new GameSettings(api.context().settings(), getConfig()), api.context().maxPlayers());
        var themes = ThemeDeck.load(readThemes());
        api.messages().registerBundle(this);
        var definition = new GameDefinition("buildbattle", "<aqua>Build Battle", settings.minimum(),
            settings.capacity(), List.of("solo", "teams", "pro", "guess-the-build"));
        GameBootstrap.start(this, definition, Map.of("teams", "doubles"), session -> {
            match = new BuildMatch(this, session, api, settings, themes);
            getServer().getPluginManager().registerEvents(new ArenaRules(match), this);
            getServer().getPluginManager().registerEvents(new PlotProtection(match::editable, player -> match.guessMode(), settings.plot()), this);
            return match.waiting();
        });
        getServer().getOnlinePlayers().forEach(match::sync);
        var tools = new PlotTools(api, match);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> event.registrar().register(commands(tools).build()));
    }

    @Override
    public void onDisable() {
        if (match != null) match.dispose();
    }

    private LiteralArgumentBuilder<CommandSourceStack> commands(PlotTools tools) {
        var host = Commands.literal("host")
            .requires(source -> source.getSender() instanceof Player player && match.host(player))
            .then(Commands.literal("start").executes(context -> match.hostStart(player(context))))
            .then(Commands.literal("cancel").executes(context -> match.hostCancel(player(context))))
            .then(Commands.literal("themes")
                .executes(context -> match.hostThemes(player(context), ""))
                .then(Commands.argument("themes", greedyString())
                    .executes(context -> match.hostThemes(player(context), getString(context, "themes")))));
        var display = Commands.literal("display")
            .then(Commands.literal("remove").executes(context -> tools.removeDisplay(player(context))))
            .then(poses(tools, "block", true))
            .then(poses(tools, "item", false));
        return Commands.literal("buildbattle").requires(source -> source.getSender() instanceof Player)
            .executes(context -> tools.open(player(context)))
            .then(Commands.literal("tools").executes(context -> tools.open(player(context))))
            .then(Commands.literal("theme").then(Commands.argument("option", integer(1, 3))
                .executes(context -> match.voteTheme(player(context), getInteger(context, "option")))))
            .then(Commands.literal("rate").then(Commands.argument("points", integer(1, Ratings.grades().size()))
                .executes(context -> match.rate(player(context), getInteger(context, "points")))))
            .then(display)
            .then(host);
    }

    private LiteralArgumentBuilder<CommandSourceStack> poses(PlotTools tools, String node, boolean block) {
        var command = Commands.literal(node).executes(context -> tools.decorate(player(context), block, PlotTools.Pose.UPRIGHT));
        for (var pose : PlotTools.Pose.values()) {
            command.then(Commands.literal(pose.name().toLowerCase(Locale.ROOT))
                .executes(context -> tools.decorate(player(context), block, pose)));
        }
        return command;
    }

    private static Player player(CommandContext<CommandSourceStack> context) {
        return (Player) context.getSource().getSender();
    }

    private YamlConfiguration readThemes() {
        var file = new File(getDataFolder(), "themes.yml");
        if (!file.isFile()) saveResource("themes.yml", false);
        var yaml = new YamlConfiguration();
        try {
            yaml.load(file);
        } catch (IOException | InvalidConfigurationException error) {
            throw new IllegalStateException("Could not load Build Battle themes.yml", error);
        }
        return yaml;
    }
}
