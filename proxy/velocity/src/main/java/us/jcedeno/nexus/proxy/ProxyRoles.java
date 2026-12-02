package us.jcedeno.nexus.proxy;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.permission.PermissionsSetupEvent;
import com.velocitypowered.api.permission.PermissionProvider;
import com.velocitypowered.api.proxy.Player;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import us.jcedeno.nexus.client.ControlPlaneClient;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.client.roles.PlayerRoleDirectory;
import us.jcedeno.nexus.client.roles.RoleCatalog;
import us.jcedeno.nexus.proto.v1.GetPlayerRolesResponse;
import us.jcedeno.nexus.proto.v1.PlayerProfile;
import us.jcedeno.nexus.proto.v1.PlayerRoles;
import us.jcedeno.nexus.proto.v1.PlayerRolesEvent;

/**
 * Grants each connected player the permission bundle of their network roles through Velocity's permission system.
 *
 * <p>Roles arrive with the TouchProfile reply at login, are re-read when {@code nexus.player.roles} announces a
 * change, and are reconciled for every online player on a fixed interval and after a broker reconnect, so a missed
 * event heals. The installed {@link RolePermissionFunction} reads the current bundle on every check, so a change
 * applies without a relog. A player whose roles cannot be read holds no role permissions.
 */
public final class ProxyRoles implements AutoCloseable {
    /** Departed players' entries are kept this long so a slow login is not dropped mid-way. */
    private static final Duration TRACKING_GRACE = Duration.ofSeconds(30);
    private final NexusProxyPlugin plugin;
    private final Logger log;
    private final PlayerRoleDirectory directory;
    private final Map<UUID, Set<String>> bundles = new ConcurrentHashMap<>();
    private final AtomicLong nextFailureLog = new AtomicLong();
    private volatile RoleCatalog catalog;
    private NexusEvents.Subscription subscription;
    private long lastRefresh = System.nanoTime();

    ProxyRoles(NexusProxyPlugin plugin, ControlPlaneClient api, RoleCatalog catalog) {
        this.plugin = plugin;
        this.log = plugin.log;
        this.catalog = catalog;
        directory = new PlayerRoleDirectory(uuids -> api.getPlayerRoles(uuids).thenApply(ProxyRoles::byPlayer), this::changed);
    }

    /** Loads the canonical catalog with the data folder's {@value RoleCatalog#OVERRIDE_FILE} override. */
    static RoleCatalog loadCatalog(Path dir, Logger log) throws java.io.IOException {
        return RoleCatalog.load(dir.resolve(RoleCatalog.OVERRIDE_FILE), log::warn);
    }

    static Map<String, List<String>> byPlayer(GetPlayerRolesResponse response) {
        return response.getPlayersList().stream().collect(Collectors.toMap(PlayerRoles::getUuid, PlayerRoles::getRolesList, (a, b) -> b));
    }

    void start() {
        subscription = plugin.events.subscribe(NexusEvents.SUBJECT_PLAYER_ROLES, PlayerRolesEvent.parser(), this::event);
        plugin.proxy.getEventManager().register(plugin, this);
    }

    /**
     * Wraps the permission function installed before Nexus. The lowest priority makes this listener run after
     * permission plugins such as LuckPerms have installed theirs, so their decisions stay the fallback.
     */
    @Subscribe(priority = Short.MIN_VALUE)
    public void onPermissionsSetup(PermissionsSetupEvent event) {
        if (!(event.getSubject() instanceof Player player)) return;
        UUID id = player.getUniqueId();
        directory.track(id);
        PermissionProvider previous = event.getProvider();
        event.setProvider(subject -> new RolePermissionFunction(() -> bundle(id), previous.createFunction(subject)));
    }

    /** Numbers the TouchProfile request that is about to start, so a later role read is never overwritten by it. */
    long loginTicket() {
        return directory.ticket();
    }

    /** Applies the roles from the login's TouchProfile reply, or reads them again when the reply failed. */
    void login(Player player, PlayerProfile profile, long ticket) {
        if (profile != null) directory.apply(player.getUniqueId(), profile.getRolesList(), ticket);
        else watch(directory.refresh(player.getUniqueId()), "login");
    }

    @Subscribe
    public void onRolesDisconnect(DisconnectEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        directory.forget(id);
        bundles.remove(id);
    }

    /** Reconciles every online player when the refresh interval has elapsed. Called from the plugin's tick. */
    void tick(Duration interval) {
        long now = System.nanoTime();
        if (now - lastRefresh < interval.toNanos()) return;
        lastRefresh = now;
        refreshOnline();
    }

    /** Re-reads every online player's roles, for example after the broker reconnected and events may be lost. */
    void refreshOnline() {
        var online = plugin.proxy.getAllPlayers().stream().map(Player::getUniqueId).toList();
        directory.retain(online, TRACKING_GRACE);
        bundles.keySet().retainAll(directory.trackedPlayers());
        watch(directory.refreshAll(online), "periodic");
    }

    /** Replaces the catalog and recomputes every tracked player's bundle. */
    void reload(RoleCatalog next) {
        catalog = next;
        directory.trackedPlayers().forEach(id -> changed(id, directory.roles(id)));
    }

    /** The player's current role permission nodes. */
    Set<String> bundle(UUID player) {
        return bundles.getOrDefault(player, Set.of());
    }

    private void event(PlayerRolesEvent event) {
        try {
            UUID id = UUID.fromString(event.getPlayerUuid());
            if (directory.tracked(id)) watch(directory.refresh(id), "event");
        } catch (IllegalArgumentException malformed) {
            // Ignore events that do not name a player.
        }
    }

    private void changed(UUID player, List<String> roles) {
        if (!directory.tracked(player)) return;
        Set<String> nodes = catalog.permissions(roles);
        if (nodes.isEmpty()) bundles.remove(player);
        else bundles.put(player, nodes);
        log.debug("Applied network roles {} to {}", roles, player);
    }

    private void watch(CompletableFuture<?> read, String reason) {
        read.exceptionally(failure -> {
            long now = System.nanoTime();
            long next = nextFailureLog.get();
            if (now - next >= 0 && nextFailureLog.compareAndSet(next, now + Duration.ofMinutes(1).toNanos())) {
                log.warn("Could not read network roles ({}); keeping the previous roles: {}", reason, failure.toString());
            }
            return null;
        });
    }

    @Override
    public void close() {
        if (subscription != null) subscription.close();
        plugin.proxy.getEventManager().unregisterListener(plugin, this);
        bundles.clear();
    }
}
