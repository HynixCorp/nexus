package us.jcedeno.nexus.core.status;

import io.papermc.paper.connection.PlayerLoginConnection;
import io.papermc.paper.event.connection.PlayerConnectionValidateLoginEvent;
import java.net.SocketAddress;
import java.util.HashMap;
import java.util.Map;
import net.kyori.adventure.text.Component;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;

/** Gates new connections and tracks pre-login connections until they join or disconnect. */
final class DrainAdmissions implements Listener {
    private final HeartbeatStatus status;
    private final Component denial;
    // The raw socket address identifies a connection across login and play, including behind Velocity.
    private final Map<SocketAddress, PlayerLoginConnection> pending = new HashMap<>();

    DrainAdmissions(HeartbeatStatus status, Component denial) {
        this.status = status;
        this.denial = denial;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    synchronized void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (status.drainRequested()) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, denial);
        } else {
            PlayerLoginConnection connection = event.getConnection();
            pending.put(connection.getAddress(), connection);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    void onValidateLogin(PlayerConnectionValidateLoginEvent event) {
        if (status.drainRequested()) event.kickMessage(denial);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    synchronized void onJoin(PlayerJoinEvent event) {
        pending.remove(event.getPlayer().getConnection().getAddress());
    }

    synchronized boolean hasPendingLogins() {
        pending.values().removeIf(connection -> !connection.isConnected());
        return !pending.isEmpty();
    }
}
