package us.jcedeno.nexus.bots;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.geysermc.mcprotocollib.network.Session;
import org.geysermc.mcprotocollib.network.event.session.SessionAdapter;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.protocol.packet.cookie.clientbound.ClientboundCookieRequestPacket;
import org.geysermc.mcprotocollib.protocol.packet.cookie.serverbound.ServerboundCookieResponsePacket;

/** Normal client cadence with a slow transaction reply and one scheduling stall. */
public final class ControlClient {
    public static void main(String[] args) throws Exception {
        try (var bot = new Bot("NexusControl", "127.0.0.1", Integer.parseInt(args[0]))) {
            bot.session.addListener(new SessionAdapter() {
                @Override public void packetReceived(Session source, Packet packet) {
                    if (packet instanceof ClientboundCookieRequestPacket cookie) {
                        var reply = new ServerboundCookieResponsePacket(cookie.getKey(), null);
                        CompletableFuture.delayedExecutor(165, TimeUnit.MILLISECONDS).execute(() -> source.send(reply));
                    }
                }
            });
            bot.session.connect(false);
            for (int i = 0; i < 500 && bot.disconnect == null; i++) {
                if (bot.ready) bot.move(i % 80 < 40 ? .11 : -.11, 0, 0, true);
                bot.tick();
                Thread.sleep(i == 320 ? 700 : 50);
            }
            if (!bot.ready || bot.disconnect != null) throw new IllegalStateException("Control disconnected: " + bot.disconnect);
        }
    }
}
