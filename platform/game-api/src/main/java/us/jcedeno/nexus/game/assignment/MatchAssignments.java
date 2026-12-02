package us.jcedeno.nexus.game.assignment;

import com.google.protobuf.InvalidProtocolBufferException;
import java.util.*;
import java.util.function.Consumer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.messaging.PluginMessageListener;
import us.jcedeno.nexus.core.status.ServerContext;
import us.jcedeno.nexus.proto.v1.MatchAssignment;

/**
 * Receives the trusted Velocity assignment channel on a private, modern-forwarded backend.
 * A game pairs parties locally. Each arrival confirms one named recipient of the complete party roster.
 */
public final class MatchAssignments implements PluginMessageListener, Listener, AutoCloseable {
    /** The reserved proxy-to-backend plugin message channel. */
    public static final String CHANNEL = "nexus:assignment";
    private static final int MAX_BYTES = 16_384;

    /** One party delivery to a specific backend player connection. */
    public record Arrival(UUID recipient, String ticketId, String mode, List<UUID> party, long sequence) {
        public Arrival { party = List.copyOf(party); }
    }

    private final Plugin plugin;
    private final ServerContext context;
    private final String mode;
    private final Consumer<Arrival> arrivals;
    private final Map<UUID, Long> lastSequence = new HashMap<>();

    private MatchAssignments(Plugin plugin, ServerContext context, String mode, Consumer<Arrival> arrivals) {
        this.plugin = plugin;
        this.context = context;
        this.mode = mode;
        this.arrivals = arrivals;
    }

    /** Installs a main-thread subscriber for this backend identity and mode. Close during plugin shutdown. */
    public static MatchAssignments listen(Plugin plugin, ServerContext context, String mode, Consumer<Arrival> arrivals) {
        var listener = new MatchAssignments(plugin, context, mode, arrivals);
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, CHANNEL, listener);
        plugin.getServer().getPluginManager().registerEvents(listener, plugin);
        return listener;
    }

    /** Validates the recipient, server identity, mode and connection-local replay order before dispatch. */
    @Override public void onPluginMessageReceived(String channel, Player player, byte[] bytes) {
        if (!CHANNEL.equals(channel) || bytes.length > MAX_BYTES || !player.isOnline()) return;
        UUID recipient = player.getUniqueId();
        Arrival arrival;
        try {
            MatchAssignment match = MatchAssignment.parseFrom(bytes);
            if (!context.serverId().equals(match.getServerId()) || !context.gameType().equals(match.getGameType())
                || !mode.equals(match.getMode()) || match.getTicketId().isBlank() || match.getTicketId().length() > 128
                || match.getPartyCount() < 1 || match.getPartyCount() > 64
                || match.getSequence() <= lastSequence.getOrDefault(recipient, 0L)) return;
            var party = new LinkedHashSet<UUID>();
            for (var member : match.getPartyList()) if (!party.add(UUID.fromString(member.getUuid()))) return;
            if (!party.contains(recipient)) return;
            arrival = new Arrival(recipient, match.getTicketId(), mode, List.copyOf(party), match.getSequence());
        } catch (InvalidProtocolBufferException | IllegalArgumentException ignored) {
            // Malformed envelopes never change the accepted sequence.
            return;
        }
        lastSequence.put(recipient, arrival.sequence());
        arrivals.accept(arrival);
    }

    /** Replay state is scoped to the live backend connection. */
    @EventHandler public void onQuit(PlayerQuitEvent event) {
        lastSequence.remove(event.getPlayer().getUniqueId());
    }

    /** Detaches the channel and clears outstanding sequence state. */
    @Override public void close() {
        plugin.getServer().getMessenger().unregisterIncomingPluginChannel(plugin, CHANNEL, this);
        HandlerList.unregisterAll(this);
        lastSequence.clear();
    }
}
