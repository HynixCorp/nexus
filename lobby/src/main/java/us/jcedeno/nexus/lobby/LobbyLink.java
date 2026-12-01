package us.jcedeno.nexus.lobby;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.client.LinkCodeClient;
import us.jcedeno.nexus.client.NexusRpcException;

/** Issues link codes and tracks the request cooldown and per-connection countdown. */
final class LobbyLink implements AutoCloseable {
    private final LobbyPlugin plugin;
    private final LinkCodeClient client;
    private final Clock clock;
    private final Set<UUID> pending = new HashSet<>();
    private final Map<UUID, Instant> retryAt = new HashMap<>();

    LobbyLink(LobbyPlugin plugin, LinkCodeClient client, Clock clock) {
        this.plugin = plugin;
        this.client = client;
        this.clock = clock;
    }

    static LobbyLink connect(LobbyPlugin plugin) {
        LinkCodeClient client = null;
        if (!plugin.backend.standalone()) {
            try {
                client = LinkCodeClient.fromEnvironment(System.getenv());
            } catch (IllegalArgumentException error) {
                plugin.getLogger().warning("Invalid control-plane configuration for /link");
            }
        }
        return new LobbyLink(plugin, client, Clock.systemUTC());
    }

    void issue(Player player) {
        var session = plugin.players.session(player);
        if (session == null) return;
        if (client == null) {
            plugin.ui.say(player, "link.unavailable");
            return;
        }
        URI dashboard = dashboard(plugin.getConfig().getString("link.dashboard-url", ""));
        if (dashboard == null) {
            plugin.ui.say(player, "link.unconfigured");
            return;
        }
        UUID id = player.getUniqueId();
        if (pending.contains(id)) {
            plugin.ui.say(player, "link.pending");
            return;
        }
        Instant now = clock.instant();
        long wait = remainingSeconds(now, retryAt.getOrDefault(id, now));
        if (wait > 0) {
            plugin.ui.say(player, "link.cooldown", "seconds", Long.toString(wait));
            return;
        }
        pending.add(id);
        retryAt.put(id, now.plusSeconds(Math.clamp(plugin.getConfig().getLong("link.cooldown-seconds", 10), 1, 300)));
        client.create(LobbyPlayers.ref(player)).whenComplete((code, failure) -> plugin.main(() -> {
            pending.remove(id);
            boolean valid = failure == null && code.expiresAt().isAfter(clock.instant());
            if (valid) retryAt.merge(id, code.expiresAt(), (first, second) -> first.isAfter(second) ? first : second);
            if (!player.isOnline() || plugin.players.session(player) != session) return;
            if (!valid) {
                plugin.ui.say(player, failureMessage(failure));
                return;
            }
            session.linkExpiresAt = code.expiresAt();
            player.sendMessage(plugin.ui.text(player, "link.code", "code", code.value())
                .clickEvent(ClickEvent.copyToClipboard(code.value())));
            player.sendMessage(plugin.ui.text(player, "link.open").clickEvent(ClickEvent.openUrl(dashboard.toASCIIString())));
        }));
    }

    Component countdown(Player player, LobbyPlayers.Session session) {
        if (session.linkExpiresAt == null) return null;
        long seconds = remainingSeconds(clock.instant(), session.linkExpiresAt);
        if (seconds > 0) return plugin.ui.text(player, "link.expires", "seconds", Long.toString(seconds));
        session.linkExpiresAt = null;
        return plugin.ui.text(player, "link.expired");
    }

    void prune() {
        Instant now = clock.instant();
        retryAt.values().removeIf(until -> !until.isAfter(now));
    }

    private static String failureMessage(Throwable failure) {
        if (LobbyPlugin.cause(failure) instanceof NexusRpcException rpc) {
            if (rpc.httpStatus() == 429 || rpc.code().equals("resource_exhausted")) return "link.limited";
            if (rpc.code().equals("unimplemented") || rpc.code().equals("permission_denied")
                || rpc.code().equals("unauthenticated")) return "link.unavailable";
        }
        return "link.failed";
    }

    static URI dashboard(String configured) {
        try {
            URI url = URI.create(configured.strip());
            if ("https".equalsIgnoreCase(url.getScheme()) && url.getHost() != null && url.getUserInfo() == null) return url;
        } catch (IllegalArgumentException ignored) {
            // An invalid URL disables the command until configured.
        }
        return null;
    }

    private static long remainingSeconds(Instant now, Instant until) {
        if (!until.isAfter(now)) return 0;
        Duration remaining = Duration.between(now, until);
        return remaining.toSeconds() + (remaining.getNano() == 0 ? 0 : 1);
    }

    @Override
    public void close() {
        if (client != null) client.close();
    }
}
