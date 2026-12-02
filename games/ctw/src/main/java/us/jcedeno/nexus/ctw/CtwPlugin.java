package us.jcedeno.nexus.ctw;

import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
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

/** Runs a fleet or hosted Capture the Wool match on Twin Strands. */
public final class CtwPlugin extends JavaPlugin {
    private Arena arena;
    private Kits kits;
    private MatchAssignments assignments;
    private CtwMatch match;

    @Override public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        api.messages().registerBundle(this);
        var settings = new GameSettings(api.context().settings(), getConfig());
        var rules = Rules.load(settings, api.context().maxPlayers());
        var world = new WorldReset(this).create("ctw", new StrandGenerator(rules.wools()));
        arena = new Arena(this, world, rules);
        kits = new Kits(this, settings, rules);
        GameBootstrap.start(this, new GameDefinition("ctw", "Capture the Wool", rules.minimum(), rules.capacity(), Rules.MODES),
            Map.of(rules.mode(), "teams-" + rules.teamSize()), session -> {
                match = new CtwMatch(session, api, rules, arena, kits);
                if (!api.standalone() && api.context().kind() == ServerKind.SERVER_KIND_MINIGAME
                        && api.context().setting("tournament.arena").isEmpty())
                    assignments = MatchAssignments.listen(this, api.context(), rules.mode(), match.teams::assigned);
                return match.waiting();
            });
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, e -> {
            var root = Commands.literal("ctw").requires(s -> s.getSender() instanceof Player);
            var kit = Commands.literal("kit");
            for (String choice : java.util.List.of("runner", "vault"))
                kit.then(Commands.literal(choice).executes(c -> match.select((Player)c.getSource().getSender(), choice)));
            var host = Commands.literal("host").requires(s -> s.getSender() instanceof Player p && match.host(p));
            for (String action : java.util.List.of("start", "cancel"))
                host.then(Commands.literal(action).executes(c -> match.hostAction((Player)c.getSource().getSender(), action)));
            e.registrar().register(root.then(kit).then(host).build());
        });
    }

    @Override public void onDisable() {
        if (assignments != null) assignments.close();
        if (kits != null) kits.close();
        if (match != null) match.cleanup();
        if (arena != null) arena.close();
    }
}
