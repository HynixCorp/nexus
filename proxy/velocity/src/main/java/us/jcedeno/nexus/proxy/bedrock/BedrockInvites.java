package us.jcedeno.nexus.proxy.bedrock;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import java.time.Duration;
import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

/** Presents an invite while retaining the command handler's normal authorization and expiry checks. */
public final class BedrockInvites {
    private static final Duration VALIDITY = Duration.ofMinutes(1);

    private BedrockInvites() {}

    /** Sends a native accept/dismiss prompt and returns whether it was delivered. */
    public static boolean show(ProxyServer proxy, Player player, String partyId, Component title, Component body,
                               Component accept, Component dismiss) {
        if (!partyId.matches("[A-Za-z0-9_-]{1,128}")) return false;
        long opened = System.nanoTime();
        return BedrockPlayers.form(player, plain(title), plain(body), List.of(plain(accept), plain(dismiss)), result -> {
            if (result == 0 && player.isActive() && System.nanoTime() - opened < VALIDITY.toNanos()) {
                proxy.getCommandManager().executeAsync(player, "party accept " + partyId);
            }
        });
    }

    private static String plain(Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }
}
