package us.jcedeno.nexus.core.roles;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.stream.Collectors;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.client.ControlPlaneClient;
import us.jcedeno.nexus.client.HttpControlPlaneClient;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.client.roles.PlayerRoleDirectory;
import us.jcedeno.nexus.client.roles.RoleCatalog;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.identity.PaperIdentity;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.core.text.Messages;
import us.jcedeno.nexus.proto.v1.PlayerRoles;
import us.jcedeno.nexus.proto.v1.PlayerRolesEvent;
import us.jcedeno.nexus.proto.v1.ServerKind;

/**
 * Applies each online player's network role bundle on a managed Paper server and shows their role prefix.
 *
 * <p>Roles are read from the control plane off the server thread while the player logs in, and the login waits a
 * bounded time for them. The bundle is attached at join and removed at quit. A {@code nexus.player.roles} event
 * re-reads the player's roles, and every online player is reconciled on a fixed interval, so role changes apply
 * without a relog even when an event is missed. A player whose roles cannot be read holds no role permissions.
 */
public final class PaperRoles implements Listener, AutoCloseable {
    /** Departed players' entries are kept this long so a login that has not reached join yet is not dropped. */
    private static final Duration TRACKING_GRACE = Duration.ofSeconds(30);

    /**
     * Role settings from the {@code roles} section of NexusCore's config.
     *
     * @param loginWait how long a login waits for the player's roles before continuing without them
     * @param refresh interval between reconciliations of every online player
     * @param chat whether chat shows the role prefix
     * @param tabList whether the tab list shows the role prefix
     */
    public record Settings(Duration loginWait, Duration refresh, boolean chat, boolean tabList) {
        /** Reads and clamps the settings. */
        public static Settings from(org.bukkit.configuration.ConfigurationSection config) {
            return new Settings(Duration.ofMillis(Math.clamp(config.getLong("roles.login-wait-millis", 1500), 0, 5000)),
                Duration.ofSeconds(Math.clamp(config.getLong("roles.refresh-seconds", 60), 5, 3600)),
                config.getBoolean("roles.display.chat", true), config.getBoolean("roles.display.tab-list", true));
        }
    }

    private final JavaPlugin plugin;
    private final ControlPlaneClient client;
    private final boolean ownsClient;
    private final NexusEvents events;
    private final Settings settings;
    private final PlayerRoleDirectory directory;
    private final RoleAttachments attachments;
    private final PaperIdentity display;
    private final boolean ownsDisplay;
    private final boolean presenceScoped;
    private final AtomicLong nextFailureLog = new AtomicLong();
    private volatile RoleCatalog catalog;
    private NexusEvents.Subscription subscription;
    private ScheduledTask maintenance;
    private volatile boolean closed;

    /**
     * Starts role permissions on a managed server with a control-plane credential, or returns {@code null} when
     * roles are disabled, the server is standalone, or no credential is available.
     */
    public static PaperRoles start(JavaPlugin plugin, NexusApi api, Map<String, String> env) {
        boolean enabled = Boolean.parseBoolean(env.getOrDefault("NEXUS_ROLES_ENABLED",
            Boolean.toString(plugin.getConfig().getBoolean("roles.enabled", true))));
        if (api.standalone() || !enabled) return null;
        // Through the agent's relay the pod's current token is added to each request.
        var access = ControlPlaneAccess.fromEnvironment(env);
        if (!access.authorized()) {
            plugin.getLogger().info("Network role permissions are off: this server has no control-plane credential");
            return null;
        }
        NexusEvents events = null;
        try {
            events = api.events();
        } catch (RuntimeException unavailable) {
            plugin.getLogger().log(Level.WARNING, "Role change events are unavailable; roles refresh on the interval only", unavailable);
        }
        var client = new HttpControlPlaneClient(access.url(), access.token(), Duration.ofSeconds(3));
        var display = plugin.getServer().getServicesManager().load(PaperIdentity.class);
        ServerKind kind = api.context().kind();
        boolean presenceScoped = kind == ServerKind.SERVER_KIND_MINIGAME || kind == ServerKind.SERVER_KIND_CUSTOM_GAME;
        var roles = new PaperRoles(plugin, api.messages(), client, true, events, loadCatalog(plugin),
            Settings.from(plugin.getConfig()), display, presenceScoped);
        try {
            roles.register();
            return roles;
        } catch (RuntimeException failure) {
            roles.close();
            throw failure;
        }
    }

    /**
     * Creates the role service. {@link #register} starts it.
     *
     * @param ownsClient whether {@link #close} also closes {@code client}
     * @param events role change events, or {@code null} to rely on the refresh interval
     */
    public PaperRoles(JavaPlugin plugin, Messages messages, ControlPlaneClient client, boolean ownsClient, NexusEvents events,
                      RoleCatalog catalog, Settings settings) {
        this(plugin, messages, client, ownsClient, events, catalog, settings, null, false);
    }

    private PaperRoles(JavaPlugin plugin, Messages messages, ControlPlaneClient client, boolean ownsClient, NexusEvents events,
                       RoleCatalog catalog, Settings settings, PaperIdentity display, boolean presenceScoped) {
        this.plugin = plugin;
        this.client = client;
        this.ownsClient = ownsClient;
        this.events = events;
        this.catalog = catalog;
        this.settings = settings;
        directory = new PlayerRoleDirectory(uuids -> client.getPlayerRoles(uuids).thenApply(response ->
            response.getPlayersList().stream().collect(Collectors.toMap(PlayerRoles::getUuid, PlayerRoles::getRolesList, (a, b) -> b))),
            (player, roles) -> Schedulers.sync(plugin, () -> refreshOnline(player)));
        attachments = new RoleAttachments(plugin);
        ownsDisplay = display == null;
        this.display = ownsDisplay ? PaperIdentity.rolesOnly(plugin, messages, settings.chat(), settings.tabList()) : display;
        this.presenceScoped = presenceScoped;
    }

    /**
     * Loads the canonical catalog with the data folder's {@value RoleCatalog#OVERRIDE_FILE} override. A malformed
     * override is reported and ignored.
     */
    public static RoleCatalog loadCatalog(JavaPlugin plugin) {
        try {
            return readCatalog(plugin);
        } catch (IOException | IllegalArgumentException invalid) {
            plugin.getLogger().severe("Ignoring the roles.json override and using the canonical role catalog: " + invalid.getMessage());
            return RoleCatalog.defaults();
        }
    }

    private static RoleCatalog readCatalog(JavaPlugin plugin) throws IOException {
        return RoleCatalog.load(plugin.getDataFolder().toPath().resolve(RoleCatalog.OVERRIDE_FILE), plugin.getLogger()::warning);
    }

    /** Subscribes to role changes, registers listeners, schedules reconciliation and covers players already online. */
    public void register() {
        if (events != null) subscription = events.subscribe(NexusEvents.SUBJECT_PLAYER_ROLES, PlayerRolesEvent.parser(), this::event);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        if (ownsDisplay) display.register();
        long period = settings.refresh().toMillis();
        maintenance = plugin.getServer().getAsyncScheduler().runAtFixedRate(plugin, ignored -> reconcile(), period, period, TimeUnit.MILLISECONDS);
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            directory.track(player.getUniqueId());
            watch(directory.refresh(player.getUniqueId()), "startup");
        }
    }

    /**
     * Rereads the role override and reapplies every online player's bundle. Call on the server thread.
     *
     * @throws IOException when the override cannot be read
     * @throws IllegalArgumentException when the override is malformed
     */
    public void reloadCatalog() throws IOException {
        catalog = readCatalog(plugin);
        plugin.getServer().getOnlinePlayers().forEach(this::apply);
    }

    /** Reads the player's roles while the login is still off the server thread, waiting a bounded time. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (closed || presenceScoped || event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) return;
        UUID id = event.getUniqueId();
        directory.track(id);
        CompletableFuture<List<String>> read = directory.refresh(id);
        watch(read, "login");
        if (settings.loginWait().isZero()) return;
        try {
            read.get(settings.loginWait().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException late) {
            // The bundle is applied when the read completes; the failure was logged.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Attaches the bundle before other join handlers check permissions. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        if (!directory.tracked(id)) {
            directory.track(id);
            watch(directory.refresh(id), "join");
        }
        apply(player);
        if (presenceScoped) {
            for (long delay : List.of(20L, 100L)) {
                plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                    if (!closed && plugin.getServer().getPlayer(id) == player) watch(directory.refresh(id), "arrival");
                }, delay);
            }
        }
    }

    /** Removes the bundle and forgets the player. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        attachments.remove(player);
        directory.forget(player.getUniqueId());
    }

    /** The roles currently applied to a player, empty when none are known. */
    public List<String> roles(UUID player) {
        return directory.roles(player);
    }

    /** The permission nodes currently attached to a player. */
    public Set<String> granted(UUID player) {
        return attachments.granted(player);
    }

    /** Re-reads every online player's roles. Runs on the reconciliation interval. */
    public void reconcile() {
        if (closed) return;
        Schedulers.sync(plugin, () -> {
            var online = plugin.getServer().getOnlinePlayers().stream().map(Player::getUniqueId).toList();
            directory.retain(online, TRACKING_GRACE);
            watch(directory.refreshAll(online), "periodic");
        });
    }

    private void event(PlayerRolesEvent event) {
        if (closed) return;
        try {
            UUID id = UUID.fromString(event.getPlayerUuid());
            if (directory.tracked(id)) watch(directory.refresh(id), "event");
        } catch (IllegalArgumentException malformed) {
            // Ignore events that do not name a player.
        }
    }

    private void refreshOnline(UUID id) {
        Player player = plugin.getServer().getPlayer(id);
        if (!closed && player != null && player.isOnline()) apply(player);
    }

    private void apply(Player player) {
        List<String> held = directory.roles(player.getUniqueId());
        if (attachments.apply(player, catalog.permissions(held))) {
            plugin.getLogger().fine(() -> "Applied network roles " + held + " to " + player.getName());
        }
        display.role(player, catalog.display(held).orElse(null));
    }

    private void watch(CompletableFuture<?> read, String reason) {
        read.exceptionally(failure -> {
            long now = System.nanoTime();
            long next = nextFailureLog.get();
            if (now - next >= 0 && nextFailureLog.compareAndSet(next, now + Duration.ofMinutes(1).toNanos())) {
                plugin.getLogger().warning("Could not read network roles (" + reason + "); keeping the previous roles: " + failure);
            }
            return null;
        });
    }

    /** Stops listening and removes every role attachment and tab-list prefix. Call on the server thread. */
    @Override
    public void close() {
        closed = true;
        HandlerList.unregisterAll(this);
        if (maintenance != null) maintenance.cancel();
        if (subscription != null) subscription.close();
        var online = plugin.getServer().getOnlinePlayers();
        attachments.clear(online);
        if (ownsDisplay) display.close();
        if (ownsClient) client.close();
    }
}
