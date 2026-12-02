package us.jcedeno.nexus.woolbattle;

import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.util.List;
import java.util.Map;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.game.world.WorldReset;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Paper entry point for Wool Battle's official queue and hosted matches. */
public final class WoolBattlePlugin extends JavaPlugin {
    private MatchAssignments assignments;
    private Match match;

    @Override public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        var context = api.context();
        var settings = new GameSettings(context.settings(), getConfig());
        boolean hosted = context.kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
        var rules = Rules.load(settings, context.maxPlayers(), hosted);
        var world = new WorldReset(this).create("woolbattle", new Arena.Generator(rules.layout()));
        var arena = new Arena(world, rules.layout());
        arena.configure();
        api.messages().registerBundle(this);
        var definition = new GameDefinition("woolbattle", "Wool Battle", rules.minimum(), rules.capacity(), List.of("teams"));
        GameBootstrap.start(this, definition, Map.of("teams", "teams-" + rules.teamSize()), session -> {
            match = new Match(session, api, rules, arena, hosted);
            getServer().getPluginManager().registerEvents(match.events, this);
            if (!api.standalone()) assignments = MatchAssignments.listen(this, context, session.mode(), match::assigned);
            return match.waiting();
        });
        getServer().getOnlinePlayers().forEach(match::joined);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var select = Commands.literal("perk").executes(ctx -> match.select((Player) ctx.getSource().getSender(), null));
            for (Perk perk : Perk.values()) {
                select.then(Commands.literal(perk.id).executes(ctx -> match.select((Player) ctx.getSource().getSender(), perk)));
            }
            var host = Commands.literal("host")
                .requires(source -> source.getSender() instanceof Player player && match.host(player))
                .then(Commands.literal("start").executes(ctx -> match.start((Player) ctx.getSource().getSender())))
                .then(Commands.literal("cancel").executes(ctx -> match.cancel((Player) ctx.getSource().getSender())));
            event.registrar().register(Commands.literal("woolbattle").requires(source -> source.getSender() instanceof Player)
                .then(select).then(host).build());
        });
    }

    @Override public void onDisable() {
        if (assignments != null) assignments.close();
    }
}
