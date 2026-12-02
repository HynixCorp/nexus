package us.jcedeno.nexus.proxy.bedrock;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Bridges forms to private modern-forwarded Paper connections. */
public final class BedrockChannel {
    private static final MinecraftChannelIdentifier ID = MinecraftChannelIdentifier.from("nexus:bedrock");
    private static final int QUERY = 0;
    private static final int FORM = 1;
    private static final int REPLY = 2;
    private static final int EDITION = 3;

    /** Consumes reserved messages on every proxy, including when Bedrock is disabled. */
    public void register(ProxyServer proxy, Object plugin) {
        proxy.getChannelRegistrar().register(ID);
        proxy.getEventManager().register(plugin, this);
    }

    /** Sends edition information to a newly joined backend. */
    @Subscribe
    public void onSwitch(ServerPostConnectEvent event) {
        var player = event.getPlayer();
        if (BedrockPlayers.isBedrock(player)) player.getCurrentServer().ifPresent(BedrockChannel::announce);
    }

    /** Only the player's current Paper connection may request a form. Client packets are dropped. */
    @Subscribe(priority = Short.MAX_VALUE)
    public void onMessage(PluginMessageEvent event) {
        if (!ID.equals(event.getIdentifier())) return;
        event.setResult(PluginMessageEvent.ForwardResult.handled());
        if (!(event.getSource() instanceof ServerConnection backend) || !current(backend)
                || !BedrockPlayers.isBedrock(backend.getPlayer())) return;
        byte[] data = event.getData();
        if (data.length == 1 && data[0] == QUERY) {
            announce(backend);
        } else if (data.length > 1 && data.length <= 24_576 && data[0] == FORM) {
            receiveForm(backend, data);
        }
    }

    private static boolean current(ServerConnection backend) {
        var player = backend.getPlayer();
        return player.isActive() && player.getCurrentServer().orElse(null) == backend;
    }

    private static void announce(ServerConnection backend) {
        backend.sendPluginMessage(ID, new byte[]{EDITION});
    }

    private static void receiveForm(ServerConnection backend, byte[] data) {
        try (var input = new DataInputStream(new ByteArrayInputStream(data, 1, data.length - 1))) {
            long high = input.readLong();
            long low = input.readLong();
            String title = input.readUTF();
            String body = input.readUTF();
            int count = input.readUnsignedByte();
            if (count == 0 || count > 54) return;
            var buttons = new ArrayList<String>(count);
            for (int i = 0; i < count; i++) buttons.add(input.readUTF());
            if (input.available() != 0) return;
            if (!BedrockPlayers.form(backend.getPlayer(), title, body, List.copyOf(buttons),
                    selection -> reply(backend, high, low, selection))) {
                reply(backend, high, low, -2);
            }
        } catch (IOException malformed) {
            // Ignore malformed traffic on the reserved channel.
        }
    }

    private static void reply(ServerConnection backend, long high, long low, int selection) {
        if (current(backend)) backend.sendPluginMessage(ID,
            ByteBuffer.allocate(1 + 2 * Long.BYTES + Integer.BYTES)
                .put((byte) REPLY).putLong(high).putLong(low).putInt(selection).array());
    }
}
