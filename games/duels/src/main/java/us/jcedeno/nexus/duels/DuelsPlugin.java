package us.jcedeno.nexus.duels;

import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import org.bukkit.Difficulty;
import org.bukkit.GameRules;
import org.bukkit.WorldCreator;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.game.world.VoidChunkGenerator;

/** Paper entry point for the concurrent Duels game server. */
public final class DuelsPlugin extends JavaPlugin {
    private Duels game;
    private DuelRatings ratings;
    private MatchAssignments assignments;

    @Override public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        api.messages().registerBundle(this);
        var rules = DuelRules.read(getConfig(), api.context());
        var lobby = getServer().getWorlds().getFirst().getSpawnLocation();
        lobby.getChunk().addPluginChunkTicket(this);
        var world = Objects.requireNonNull(getServer().createWorld(new WorldCreator("duels_arenas")
            .generator(new VoidChunkGenerator()).generateStructures(false)), "Could not create Duels world");
        world.setAutoSave(false);
        world.setViewDistance(rules.viewDistance());
        world.setSimulationDistance(rules.simulationDistance());
        world.setDifficulty(Difficulty.NORMAL);
        world.setGameRule(GameRules.SPAWN_MOBS, false);
        world.setGameRule(GameRules.ADVANCE_TIME, false);
        world.setGameRule(GameRules.ADVANCE_WEATHER, false);
        world.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        world.setTime(6000);
        var preferences = getServer().getServicesManager().load(PaperPreferences.class);
        HotbarLayouts layouts = preferences == null ? new HotbarLayouts.Memory()
            : new HotbarLayouts.Network(this, preferences, rules.kits().keySet());
        game = new Duels(this, api, rules, world, lobby, Clock.systemUTC(), layouts);
        ratings = new DuelRatings(game, api.standalone());
        if (!api.standalone()) assignments = MatchAssignments.listen(this, api.context(), rules.mode(), game::arrive);
        getServer().getPluginManager().registerEvents(new DuelEvents(game), this);
        getServer().getPluginManager().registerEvents(new Listener() {
            @EventHandler public void join(PlayerJoinEvent event) { ratings.show(event.getPlayer(), false); }
        }, this);
        getServer().getScheduler().runTaskTimer(this, game::tick, 1, 1);
        var commands = new DuelCommands(game, ratings);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            event.registrar().register("duel", "Challenge a player, queue, or inspect results", List.of(), commands);
            event.registrar().register("spectate", "Watch a duel or leave spectator mode", List.of(), commands.spectate());
            event.registrar().register("kitlayout", "Edit a Duels hotbar", List.of(), commands.layout());
        });
        getServer().getOnlinePlayers().forEach(game::join);
    }

    @Override public void onDisable() {
        if (assignments != null) assignments.close();
        if (ratings != null) ratings.close();
        if (game != null) game.close();
    }
}
