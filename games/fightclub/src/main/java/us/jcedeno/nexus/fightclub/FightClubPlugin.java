package us.jcedeno.nexus.fightclub;

import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.io.File;
import java.util.List;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.world.DuelRings;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Paper entry point for official and player-hosted solo FightClub tournaments. */
public final class FightClubPlugin extends JavaPlugin {
    private DuelRings rings;
    private ClubMatch match;
    private NexusApi core;

    @Override public void onEnable() {
        saveDefaultConfig();
        core = NexusApi.get();
        core.messages().registerBundle(this);
        var cfg = new GameSettings(core.context().settings(), getConfig());
        var modes = List.of("solo", "modern");
        String mode = cfg.string("game.mode", "solo");
        if (!modes.contains(mode)) throw new IllegalArgumentException("Unsupported FightClub game.mode: " + mode);
        String defaultKit = mode.equals("modern") ? "modern" : "classic";
        int max = cfg.integer("fightclub.max-players", 24, 2, 64);
        max = cfg.integer("game.max-players", max, 1, max);
        if (core.context().maxPlayers() > 0) max = Math.min(core.context().maxPlayers(), max);
        if (max < 2) throw new IllegalArgumentException("FightClub needs at least two participant slots");
        int min = cfg.integer("fightclub.min-players", 2, 2, max);
        String kit = cfg.string("fightclub.kit", defaultKit);
        String resource = kit.equals("modern") ? "kits-modern.yml" : "kits.yml";
        var kitFile = new File(getDataFolder(), resource);
        if (!kitFile.isFile()) saveResource(resource, false);
        var equipment = new Equipment(YamlConfiguration.loadConfiguration(kitFile), kit);
        rings = new DuelRings(this, max, cfg.integer("fightclub.build-blocks-per-tick", 512, 32, 8192));
        var definition = new GameDefinition("fightclub", "FightClub", min, max, modes);
        GameBootstrap.start(this, definition, session -> {
            match = new ClubMatch(session, core, rings, equipment, cfg);
            getServer().getPluginManager().registerEvents(new ClubEvents(match), this);
            return match.lobby(false);
        });
        registerHostCommands();
        getServer().getOnlinePlayers().forEach(match::welcome);
    }

    private void registerHostCommands() {
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
            event.registrar().register(Commands.literal("fightclub")
                .requires(source -> mayHost(source.getSender()))
                .then(Commands.literal("start").executes(ctx -> {
                    match.host(ctx.getSource().getSender(), true);
                    return 1;
                }))
                .then(Commands.literal("cancel").executes(ctx -> {
                    match.host(ctx.getSource().getSender(), false);
                    return 1;
                })).build()));
    }

    private boolean mayHost(CommandSender sender) {
        return core.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME &&
            (sender instanceof ConsoleCommandSender || sender instanceof Player player &&
                (player.hasPermission("nexus.fightclub.host") || core.context().ownerUuid().filter(player.getUniqueId().toString()::equalsIgnoreCase).isPresent()));
    }

    @Override public void onDisable() {
        if (match != null) match.close();
        if (rings != null) rings.close();
    }
}
