package us.jcedeno.nexus.skyblock;

import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.persistence.SnapshotPrepareEvent;
import us.jcedeno.nexus.core.status.SessionReporter;

/** Paper entry point for one snapshot-backed SkyBlock realm. */
public final class SkyBlockPlugin extends JavaPlugin implements Listener {
    private SkyBlockRealm realm;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        var api = NexusApi.get();
        api.messages().registerBundle(this);
        var config = RealmConfig.load(getConfig());
        realm = new SkyBlockRealm(this, api, config, SessionReporter.start(this));
        var commands = new IslandCommands(realm);
        getServer().getPluginManager().registerEvents(new RealmProtection(realm), this);
        getServer().getPluginManager().registerEvents(this, this);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var command = Commands.literal("island").requires(source -> source.getSender() instanceof Player)
                .executes(context -> commands.run((Player) context.getSource().getSender(), ""))
                .then(Commands.argument("action", StringArgumentType.greedyString())
                    .suggests((context, builder) -> commands.suggest(builder))
                    .executes(context -> commands.run((Player) context.getSource().getSender(),
                        StringArgumentType.getString(context, "action"))));
            event.registrar().register(command.build(), "Manage your SkyBlock island", java.util.List.of("is", "skyblock"));
        });
        realm.start();
    }

    /** Includes the latest realm ledger and market receipts in an online snapshot. */
    @EventHandler
    public void prepareSnapshot(SnapshotPrepareEvent event) {
        event.flush(realm::checkpointForSnapshot);
    }

    @Override
    public void onDisable() {
        if (realm != null) realm.close();
    }
}
