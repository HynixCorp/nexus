package us.jcedeno.nexus.walls;

import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.bukkit.GameRules;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.*;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.game.world.WorldReset;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Runs one ephemeral Walls match, including host commands and the trusted assignment subscription. */
public final class WallsPlugin extends JavaPlugin {
    private WorldReset reset;
    private World world;
    private WallsMatch match;
    private MatchAssignments assignments;

    @Override public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        api.messages().registerBundle(this);
        var context = api.context();
        var rules = Rules.load(getConfig(), context.settings(), context.maxPlayers(), context.kind() == ServerKind.SERVER_KIND_CUSTOM_GAME);
        reset = new WorldReset(this);
        world = reset.create("walls", new BasinGenerator(rules));
        world.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        world.setGameRule(GameRules.MOB_GRIEFING, false);
        world.setGameRule(GameRules.FIRE_SPREAD_RADIUS_AROUND_PLAYER, 0);
        var basin = new Basin(world, rules);
        var loads = new java.util.ArrayList<CompletableFuture<?>>();
        for (int x = -rules.radius() >> 4; x <= rules.radius() >> 4; x++) {
            for (int z = -rules.radius() >> 4; z <= rules.radius() >> 4; z++) {
                loads.add(world.getChunkAtAsync(x, z).thenAccept(chunk -> {
                    if (isEnabled()) chunk.addPluginChunkTicket(this);
                }));
            }
        }
        var loaded = CompletableFuture.allOf(loads.toArray(CompletableFuture[]::new)).thenRun(() -> {
            for (int team = 0; team < 4; team++) basin.stockTrial(team);
        });
        loaded.exceptionally(error -> {
            getLogger().log(java.util.logging.Level.SEVERE, "Walls arena generation failed", error);
            getServer().getScheduler().runTask(this, () -> match.game.end(List.of()));
            return null;
        });
        var definition = new GameDefinition("walls", "Walls", rules.minimum(), rules.capacity(), Rules.MODES);
        GameBootstrap.start(this, definition, Map.of(rules.mode(), "teams-" + rules.teamSize()), session -> {
            match = new WallsMatch(session, rules, basin, () -> loaded.isDone() && !loaded.isCompletedExceptionally());
            return match.waiting();
        });
        assignments = MatchAssignments.listen(this, context, rules.mode(), match::assigned);
        getServer().getOnlinePlayers().forEach(match::joined);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, e -> {
            var root = Commands.literal("walls").requires(s -> s.getSender() instanceof Player);
            var classes = Commands.literal("class").executes(c -> match.tell((Player)c.getSource().getSender(), "classes"));
            for (var role : Abilities.Role.values()) classes.then(Commands.literal(role.id())
                .executes(c -> match.abilities.select((Player)c.getSource().getSender(), role)));
            root.then(classes).then(Commands.literal("ability").executes(c -> match.abilities.activate((Player)c.getSource().getSender())));
            root.then(Commands.literal("host").requires(s -> s.getSender() instanceof Player p && match.host(p))
                .then(Commands.literal("start").executes(c -> match.control((Player)c.getSource().getSender(), true)))
                .then(Commands.literal("cancel").executes(c -> match.control((Player)c.getSource().getSender(), false))));
            e.registrar().register(root.build());
        });
    }

    @Override public void onDisable() {
        if (assignments != null) assignments.close();
        if (match != null) match.abilities.close();
        if (world != null) {
            org.bukkit.event.HandlerList.unregisterAll(this);
            var lobby = getServer().getWorlds().getFirst().getSpawnLocation();
            world.getPlayers().forEach(p -> p.teleport(lobby));
            world.removePluginChunkTickets(this);
            if (world.getPlayers().isEmpty() && !getServer().isStopping()) reset.delete(world);
        }
    }
}
