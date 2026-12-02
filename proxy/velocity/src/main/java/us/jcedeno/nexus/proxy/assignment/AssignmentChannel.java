package us.jcedeno.nexus.proxy.assignment;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import java.util.concurrent.atomic.AtomicLong;
import us.jcedeno.nexus.proto.v1.MatchAssignment;

/** Delivers broker-authenticated matchmaking rosters over an established backend connection. */
public final class AssignmentChannel {
    private static final MinecraftChannelIdentifier ID = MinecraftChannelIdentifier.from("nexus:assignment");
    private final AtomicLong sequence = new AtomicLong();

    /** Installs the channel interceptor before accepting transfers. */
    public void register(ProxyServer proxy, Object plugin) {
        proxy.getChannelRegistrar().register(ID);
        proxy.getEventManager().register(plugin, this);
    }

    /** Reserves this channel for proxy sends and consumes all incoming packets on it. */
    @Subscribe(priority = Short.MAX_VALUE)
    public void onPluginMessage(PluginMessageEvent event) {
        if (ID.equals(event.getIdentifier())) event.setResult(PluginMessageEvent.ForwardResult.handled());
    }

    /** Sends only to the backend and recipient named by this ticket. */
    public void deliver(ServerConnection connection, MatchAssignment match) {
        if (match.getTicketId().isBlank() || match.getGameType().isBlank() || match.getMode().isBlank()
            || !connection.getServerInfo().getName().equals(match.getServerId())) return;
        String recipient = connection.getPlayer().getUniqueId().toString();
        if (match.getPartyList().stream().noneMatch(player -> player.getUuid().equals(recipient))) return;
        connection.sendPluginMessage(ID, match.toBuilder().setSequence(sequence.incrementAndGet()).build().toByteArray());
    }
}
