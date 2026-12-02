package us.jcedeno.nexus.core.identity;

import io.papermc.paper.event.player.AsyncChatEvent;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import us.jcedeno.nexus.client.roles.RoleDefinition;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.text.Messages;

/** Composes the network's cached role, supporter, guild and cosmetic identity in Paper. */
public final class PaperIdentity implements Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final Messages messages;
    private final IdentityFormat format;
    private final boolean chat, tab, nametags, roleChat, roleTab, roleNametags;
    private final Map<UUID, IdentityFormat.Tags> tags = new ConcurrentHashMap<>();
    private final Set<UUID> gameTeams = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Component> listNames = new HashMap<>();
    private final NameTags boards = new NameTags();
    private volatile IdentityCosmetics cosmetics;
    private IdentitySources sources;
    private BukkitTask tick;

    /** Installs the compositor. API sources are optional on standalone servers. */
    public static PaperIdentity start(JavaPlugin plugin, NexusApi api, Map<String, String> env) {
        var config = plugin.getConfig();
        List<IdentityFormat.Part> order;
        try {
            order = IdentityFormat.order(config.getStringList("identity.order"));
        } catch (IllegalArgumentException invalid) {
            plugin.getLogger().warning(invalid.getMessage() + "; using the default identity order");
            order = IdentityFormat.DEFAULT_ORDER;
        }
        var display = new PaperIdentity(plugin, api.messages(), order,
            config.getBoolean("identity.chat", true), config.getBoolean("identity.tab-list", true),
            config.getBoolean("identity.name-tags", true), config.getBoolean("roles.display.chat", true),
            config.getBoolean("roles.display.tab-list", true), config.getBoolean("roles.display.name-tags", true));
        if (!api.standalone()) {
            display.sources = IdentitySources.start(plugin, api, env, display::remote);
        }
        plugin.getServer().getServicesManager().register(PaperIdentity.class, display, plugin, ServicePriority.Normal);
        display.register();
        display.tick = plugin.getServer().getScheduler().runTaskTimer(plugin, display::updateDisplays, 1, 20);
        return display;
    }

    /** Creates a role-only compositor for callers that manage their own PaperRoles lifecycle. */
    public static PaperIdentity rolesOnly(JavaPlugin plugin, Messages messages, boolean chat, boolean tabList) {
        return new PaperIdentity(plugin, messages, IdentityFormat.DEFAULT_ORDER, chat, tabList, false, chat, tabList, false);
    }

    PaperIdentity(JavaPlugin plugin, Messages messages, List<IdentityFormat.Part> order,
                          boolean chat, boolean tab, boolean nametags, boolean roleChat, boolean roleTab, boolean roleNametags) {
        this.plugin = plugin;
        this.messages = messages;
        this.format = new IdentityFormat(messages, order);
        this.chat = chat;
        this.tab = tab;
        this.nametags = nametags;
        this.roleChat = roleChat;
        this.roleTab = roleTab;
        this.roleNametags = roleNametags;
    }

    /** Registers Paper events. Call once on the server thread. */
    public void register() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        if (sources != null) plugin.getServer().getOnlinePlayers().forEach(sources::join);
    }

    /** Updates the visible role after the permission bundle has been reconciled. */
    public void role(Player player, RoleDefinition role) {
        Component prefix = role == null ? Component.empty() : messages.parse(role.prefix());
        update(player, old -> new IdentityFormat.Tags(prefix, role != null && role.staff(), old.supporter(), old.guild()));
    }

    void remote(Player player, SupporterIdentity supporter, String guild) {
        update(player, old -> new IdentityFormat.Tags(old.role(), old.staff(), supporter, guild));
    }

    private void update(Player player, Function<IdentityFormat.Tags, IdentityFormat.Tags> change) {
        UUID id = player.getUniqueId();
        var next = change.apply(tags.getOrDefault(id, IdentityFormat.Tags.EMPTY));
        if (next.equals(IdentityFormat.Tags.EMPTY)) tags.remove(id);
        else tags.put(id, next);
        updateTab(player, globalStyle(player, plugin.getServer().getOnlinePlayers()));
    }

    /** Applies the composed name through the game's installed chat renderer. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        if (!chat) return;
        UUID id = event.getPlayer().getUniqueId();
        var identity = tags.getOrDefault(id, IdentityFormat.Tags.EMPTY);
        var visible = roleChat ? identity : identity.withoutRole();
        var provider = cosmetics;
        if (provider == null && visible.equals(IdentityFormat.Tags.EMPTY)) return;
        var previous = event.renderer();
        event.renderer((source, name, content, viewer) -> {
            var style = style(provider, id, viewer);
            if (gameTeams.contains(id)) {
                style = new IdentityCosmetics.Style(null, style.title());
            } else if (style.nameColor() == null && !identity.staff() && visible.role().equals(Component.empty())) {
                style = new IdentityCosmetics.Style(identity.supporter().at(Instant.now()).chatColor(), style.title());
            }
            return previous.render(source, format.name(viewer, name, visible, style),
                provider == null ? content : provider.message(id, viewer, content), viewer);
        });
    }

    /** Starts loading identity data after Paper admits the player. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (sources != null) sources.join(event.getPlayer());
    }

    /** Frees the departing player's cached data and teams. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        if (sources != null) sources.quit(id);
        tags.remove(id);
        gameTeams.remove(id);
        boards.forget(id);
        clearTab(player);
    }

    private IdentityFormat.Tags visible(UUID player, boolean role) {
        var identity = tags.getOrDefault(player, IdentityFormat.Tags.EMPTY);
        return role ? identity : identity.withoutRole();
    }

    void updateDisplays() {
        cosmetics = plugin.getServer().getServicesManager().load(IdentityCosmetics.class);
        var online = plugin.getServer().getOnlinePlayers();
        Map<UUID, IdentityCosmetics.Style> shared = new HashMap<>();
        for (Player player : online) {
            var team = player.getScoreboard().getEntryTeam(player.getName());
            if (team != null && !boards.owns(player.getScoreboard(), player.getUniqueId(), team)) gameTeams.add(player.getUniqueId());
            else gameTeams.remove(player.getUniqueId());
            var style = globalStyle(player, online);
            shared.put(player.getUniqueId(), style);
            updateTab(player, style);
        }
        if (nametags) {
            boards.update(online, (subject, viewer) -> {
                var id = subject.getUniqueId();
                var style = viewer instanceof Player ? style(cosmetics, id, viewer) : shared.get(id);
                return format.nameTag(viewer, visible(id, roleNametags), style.nameColor());
            });
        }
    }

    private IdentityCosmetics.Style globalStyle(Player subject, Collection<? extends Player> online) {
        var provider = cosmetics;
        var id = subject.getUniqueId();
        var own = style(provider, id, subject);
        if (own.equals(IdentityCosmetics.Style.NONE)) return own;
        for (Player viewer : online) {
            if (!own.equals(style(provider, id, viewer))) return IdentityCosmetics.Style.NONE;
        }
        return own;
    }

    private void updateTab(Player player, IdentityCosmetics.Style style) {
        if (!tab) return;
        UUID id = player.getUniqueId();
        var plain = Component.text(player.getName());
        var current = player.playerListName();
        var ours = listNames.get(id);
        if (ours == null ? current != null && !current.equals(plain) : !ours.equals(current)) {
            listNames.remove(id);
            return;
        }
        var team = player.getScoreboard().getEntryTeam(player.getName());
        if (team != null && !boards.owns(player.getScoreboard(), id, team)) {
            clearTab(player);
            return;
        }
        var next = format.name(player, plain, visible(id, roleTab), style);
        if (next.equals(plain)) clearTab(player);
        else if (!next.equals(ours)) {
            player.playerListName(next);
            listNames.put(id, next);
        }
    }

    private void clearTab(Player player) {
        var previous = listNames.remove(player.getUniqueId());
        if (previous != null && previous.equals(player.playerListName())) player.playerListName(null);
    }

    private static IdentityCosmetics.Style style(IdentityCosmetics provider, UUID subject, Audience viewer) {
        return provider == null ? IdentityCosmetics.Style.NONE : provider.style(subject, viewer);
    }

    /** Stops refreshes and restores the names and scoreboard entries this compositor owns. */
    @Override
    public void close() {
        HandlerList.unregisterAll(this);
        if (tick != null) tick.cancel();
        if (sources != null) sources.close();
        plugin.getServer().getOnlinePlayers().forEach(this::clearTab);
        boards.clear();
        tags.clear();
        gameTeams.clear();
        cosmetics = null;
    }
}
