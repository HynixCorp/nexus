package us.jcedeno.nexus.races;

import java.util.Map;
import java.util.logging.Level;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.client.preferences.PreferencesClient;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.game.world.VoidChunkGenerator;
import us.jcedeno.nexus.game.world.WorldReset;

/** Paper entry point for the four procedural race queues. */
public final class RacesPlugin extends JavaPlugin {
    private WorldReset worlds;
    private World world;
    private RaceArena arena;
    private RaceMatch match;
    private RaceRecords records;
    private MatchAssignments assignments;

    @Override public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        api.messages().registerBundle(this);
        var settings = RaceSettings.load(getConfig(), api.context());
        var lobby = getServer().getWorlds().getFirst().getSpawnLocation();
        worlds = new WorldReset(this);
        world = worlds.create("races", new VoidChunkGenerator());
        world.setAutoSave(false);
        world.setGameRule(org.bukkit.GameRules.SPAWN_MOBS, false);
        world.setGameRule(org.bukkit.GameRules.SPAWN_PHANTOMS, false);
        world.setGameRule(org.bukkit.GameRules.ADVANCE_WEATHER, false);
        var course = new RaceCourse(settings);
        arena = new RaceArena(this, world, course, settings.buildBudget());
        records = RaceRecords.open(api.standalone() ? null : PreferencesClient.fromEnvironment(System.getenv()),
            getDataFolder().toPath(), settings);
        api.status().metadata("course", settings.course());
        var definition = new GameDefinition("races", "Races", settings.minimum(), settings.capacity(), RaceSettings.Mode.ids());
        GameBootstrap.start(this, definition, Map.of(settings.mode().id(), "solo"), session -> {
            match = new RaceMatch(session, api, settings, course, arena, records, world, lobby);
            return match.waiting();
        });
        assignments = MatchAssignments.listen(this, api.context(), settings.mode().id(), match::assignment);
        getServer().getPluginManager().registerEvents(new RaceEvents(match), this);
        getServer().getOnlinePlayers().forEach(match::join);
        commands();
    }

    private void commands() {
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var host = Commands.literal("host")
                .requires(source -> source.getSender() instanceof Player player && match.host(player))
                .then(Commands.literal("start").executes(ctx -> match.hostRequest((Player) ctx.getSource().getSender(), true)))
                .then(Commands.literal("cancel").executes(ctx -> match.hostRequest((Player) ctx.getSource().getSender(), false)));
            var root = Commands.literal("race").requires(source -> source.getSender() instanceof Player)
                .then(Commands.literal("best").executes(ctx -> {
                    match.personalBest((Player) ctx.getSource().getSender());
                    return 1;
                }))
                .then(Commands.literal("reset").executes(ctx -> {
                    match.reset((Player) ctx.getSource().getSender());
                    return 1;
                }))
                .then(Commands.literal("use").executes(ctx -> {
                    match.useItem((Player) ctx.getSource().getSender());
                    return 1;
                }))
                .then(host);
            event.registrar().register(root.build());
        });
    }

    @Override public void onDisable() {
        if (assignments != null) assignments.close();
        if (match != null) match.close();
        if (records != null) records.close();
        if (arena != null) arena.close();
        if (world != null && world.getPlayers().isEmpty()) {
            try {
                worlds.delete(world).exceptionally(failure -> {
                    getLogger().log(Level.WARNING, "Could not delete the Races arena directory", failure);
                    return null;
                });
            } catch (IllegalStateException failure) {
                getLogger().log(Level.WARNING, "Could not unload the Races arena", failure);
            }
        }
    }
}
