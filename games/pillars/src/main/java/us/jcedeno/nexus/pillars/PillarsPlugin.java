package us.jcedeno.nexus.pillars;

import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.util.List;
import java.util.Random;
import org.bukkit.GameRules;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.game.world.WorldReset;

/** Boots one ephemeral official or hosted Pillars match. */
public final class PillarsPlugin extends JavaPlugin {
    private MatchAssignments assignments;
    private WorldReset worlds;
    private World arena;

    @Override public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        api.messages().registerBundle(this);
        var settings = new GameSettings(api.context().settings(), getConfig());
        String seed = settings.string("pillars.seed", "");
        var random = seed.isBlank() ? new Random() : new Random(Long.parseLong(seed));
        var rules = PillarsRules.load(settings, getConfig(), random);
        var ring = new Ring(rules);
        worlds = new WorldReset(this);
        arena = worlds.create("pillars", ring);
        arena.setAutoSave(false);
        arena.setGameRule(GameRules.SPAWN_MOBS, false);
        arena.setGameRule(GameRules.MOB_GRIEFING, false);
        arena.setGameRule(GameRules.IMMEDIATE_RESPAWN, true);
        arena.setGameRule(GameRules.SHOW_DEATH_MESSAGES, false);
        arena.setGameRule(GameRules.ADVANCE_TIME, false);
        arena.setGameRule(GameRules.ADVANCE_WEATHER, false);
        arena.setTime(6000);
        arena.getWorldBorder().setCenter(0.5, 0.5);
        arena.getWorldBorder().setSize(2 * (ring.radius + rules.spacing()));
        var alerts = new DropAlerts(this);
        var definition = new GameDefinition("pillars", "Pillars", rules.minimum(), rules.seats(), List.of("solo"));
        GameBootstrap.start(this, definition, session -> {
            var match = new PillarsMatch(session, api, rules, ring, arena, random, alerts);
            assignments = MatchAssignments.listen(this, api.context(), session.mode(), match::assignment);
            commands(match, alerts);
            return match.waiting();
        });
    }

    private void commands(PillarsMatch match, DropAlerts alerts) {
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var root = Commands.literal("pillars").requires(s -> s.getSender() instanceof Player);
            var host = Commands.literal("host").requires(s -> s.getSender() instanceof Player p && match.host(p));
            for (String command : List.of("start", "cancel"))
                host.then(Commands.literal(command).executes(c -> match.hostRequest((Player)c.getSource().getSender(), command.equals("start"))));
            var notices = Commands.literal("alerts");
            for (String value : List.of("on", "off"))
                notices.then(Commands.literal(value).executes(c -> alerts.set((Player)c.getSource().getSender(), value.equals("on"))));
            event.registrar().register(root.then(host).then(notices).build());
        });
    }

    @Override public void onDisable() {
        if (assignments != null) assignments.close();
        if (arena != null) {
            var lobby = getServer().getWorlds().getFirst().getSpawnLocation();
            arena.getPlayers().forEach(p -> p.teleport(lobby));
            arena.removePluginChunkTickets(this);
            try {
                worlds.delete(arena).exceptionally(error -> { getLogger().warning(error.toString()); return null; });
            } catch (IllegalStateException error) {
                getLogger().warning("Arena retirement: " + error.getMessage());
            }
        }
    }
}
