package us.jcedeno.nexus.survival;

import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import io.papermc.paper.event.world.WorldGameRuleChangeEvent;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.GameRules;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.WorldInitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.persistence.SnapshotPrepareEvent;
import us.jcedeno.nexus.core.scheduler.Schedulers;

/** In-world owner console for a persistent Nexus Paper server. */
public final class SurvivalPlugin extends JavaPlugin implements Listener {
    NexusApi api;
    ServerDirectory directory;
    WorldOptions world;
    WorldModeration moderation;
    HostingConsole hosting;
    private ServerMenus menus;
    private ConfigWriter writer;
    int idleSeconds;
    private final IdleNotice idle = new IdleNotice();
    private final WorldPermissions permissions = new WorldPermissions();
    private CompletableFuture<OptionalLong> restore;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        writer = new ConfigWriter(getDataFolder().toPath().resolve("config.yml"), getLogger());
        api = NexusApi.get();
        api.messages().registerBundle(this);
        moderation = new WorldModeration(this);
        directory = new ServerDirectory(this);
        world = new WorldOptions(this);
        if (!api.standalone() && "true".equals(System.getenv("NEXUS_HOSTING"))) {
            hosting = new HostingConsole(api.context().serverId());
            getServer().getPluginManager().registerEvents(new HostedSignCommands(getConfig().getStringList("world.sign-commands")), this);
            Bukkit.getWorlds().forEach(world -> world.setGameRule(GameRules.COMMAND_BLOCKS_WORK, false));
        }
        menus = new ServerMenus(this);
        var moderationCommands = new ModerationCommands(this, moderation);
        idleSeconds = getConfig().getInt("idle-timeout-seconds");
        try { idleSeconds = Integer.parseInt(System.getenv("NEXUS_IDLE_TIMEOUT_SECONDS")); }
        catch (NumberFormatException ignored) { /* Use configured fallback. */ }
        if (!api.standalone()) restore = Schedulers.async(this, RestoreNotice::read);
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getPluginManager().registerEvents(new VisitorSafety(this), this);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var server = Commands.literal("server").requires(source -> source.getSender() instanceof Player)
                .executes(ctx -> { menus.home((Player) ctx.getSource().getSender()); return 1; });
            moderationCommands.addManagerTools(server);
            event.registrar().register(server.build(), "Open the survival server menu", List.of("srv"));
            moderationCommands.register(event.registrar());
        });
        Bukkit.getOnlinePlayers().forEach(directory::join);
        long interval = Math.max(5, getConfig().getInt("refresh-seconds")) * 20L;
        Bukkit.getScheduler().runTaskTimer(this, directory::refresh, 1, interval);
    }

    void persist() { writer.save(getConfig().saveToString()); }

    @EventHandler
    void prepareSnapshot(SnapshotPrepareEvent event) {
        event.flush(() -> writer.save(getConfig().saveToString()));
    }

    Component msg(Audience audience, String key, Object... pairs) {
        var resolvers = new TagResolver[pairs.length / 2];
        for (int i = 0; i < resolvers.length; i++)
            resolvers[i] = Placeholder.unparsed((String) pairs[2 * i], String.valueOf(pairs[2 * i + 1]));
        return api.messages().translate(audience, "NexusSurvival:survival." + key, resolvers);
    }

    void notice(Player player, String key) {
        if (player.isOnline()) player.sendActionBar(msg(player, key));
    }

    boolean owner(Player p) { return isEnabled() && p.isOnline() && directory.roles().of(p.getUniqueId()) == Roles.Role.OWNER; }
    boolean admin(Player p) { return isEnabled() && p.isOnline() && directory.roles().of(p.getUniqueId()).managesWorld(); }

    void refreshAttachments() {
        if (directory == null) return;
        for (Player player : Bukkit.getOnlinePlayers()) {
            permissions.apply(this, player, directory.roles().of(player.getUniqueId()));
        }
    }

    @EventHandler
    void join(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        directory.join(player);
        String denial = "last-denial." + player.getUniqueId();
        if (owner(player) && getConfig().contains(denial)) {
            player.sendMessage(msg(player, "blocked", "value", getConfig().getString(denial)));
            getConfig().set(denial, null);
            persist();
        }
        if (restore != null) {
            Schedulers.onMain(this, restore, (seconds, error) -> {
                if (error == null && player.isOnline()) seconds.ifPresent(s -> player.sendMessage(msg(player, "restored", "value", s)));
            });
            restore = null;
        }
        Bukkit.getScheduler().runTask(this, this::occupancy);
    }

    @EventHandler
    void quit(PlayerQuitEvent event) {
        permissions.remove(event.getPlayer());
        Bukkit.getScheduler().runTask(this, this::occupancy);
    }

    private void occupancy() {
        var players = Bukkit.getOnlinePlayers();
        Player sole = players.size() == 1 ? players.iterator().next() : null;
        if (!api.standalone() && idle.shouldWarn(sole == null ? null : sole.getUniqueId(), idleSeconds) && sole != null) {
            sole.sendMessage(msg(sole, "idle", "value", duration(sole, idleSeconds)));
        }
    }

    Component durationComponent(Player player, int seconds) {
        boolean minutes = seconds >= 60 && seconds % 60 == 0;
        return msg(player, minutes ? "minutes" : "seconds", "value", minutes ? seconds / 60 : seconds);
    }

    String duration(Player player, int seconds) {
        return net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(durationComponent(player, seconds));
    }

    @EventHandler
    public void hostedWorldInit(WorldInitEvent event) {
        if (hosting != null) event.getWorld().setGameRule(GameRules.COMMAND_BLOCKS_WORK, false);
    }

    @EventHandler
    public void hostedGameRuleChange(WorldGameRuleChangeEvent event) {
        if (hosting != null && event.getGameRule().equals(GameRules.COMMAND_BLOCKS_WORK)) {
            event.setValue("false");
        }
    }

    @Override
    public void onDisable() {
        Bukkit.getOnlinePlayers().forEach(permissions::remove);
        if (writer != null) writer.close();
        if (hosting != null) hosting.close();
    }
}
