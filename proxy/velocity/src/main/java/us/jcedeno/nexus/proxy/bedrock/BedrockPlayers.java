package us.jcedeno.nexus.proxy.bedrock;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import java.util.List;
import java.util.UUID;
import java.util.function.IntConsumer;
import org.geysermc.cumulus.form.SimpleForm;
import org.geysermc.floodgate.api.FloodgateApi;

/** Uses Floodgate's authenticated session, including when its effective UUID is a Java account. */
public final class BedrockPlayers {
    private static volatile boolean installed;

    private BedrockPlayers() {}

    /** Enables API access only when Velocity loaded the optional Floodgate plugin. */
    public static void initialize(ProxyServer proxy) {
        installed = proxy.getPluginManager().getPlugin("floodgate").isPresent();
    }

    /** Returns whether this login came through Floodgate. */
    public static boolean isBedrock(Player player) {
        return installed && Api.originalId(player.getUniqueId()) != null;
    }

    /** Returns the effective identity followed by the original Bedrock UUID when linked. */
    public static List<UUID> moderationIds(Player player) {
        UUID effective = player.getUniqueId();
        return moderationIds(effective, installed ? Api.originalId(effective) : null);
    }

    static List<UUID> moderationIds(UUID effective, UUID original) {
        return original == null || original.equals(effective) ? List.of(effective) : List.of(effective, original);
    }

    /** Sends a native form, reporting its selected button or -1 on dismissal. */
    public static boolean form(Player player, String title, String body, List<String> buttons, IntConsumer answer) {
        return installed && Api.form(player.getUniqueId(), title, body, buttons, answer);
    }

    // The nested class is resolved only with the optional dependency installed.
    private static final class Api {
        static UUID originalId(UUID effective) {
            var api = FloodgateApi.getInstance();
            var player = api == null ? null : api.getPlayer(effective);
            return player == null ? null : player.getJavaUniqueId();
        }

        static boolean form(UUID player, String title, String body, List<String> buttons, IntConsumer answer) {
            var api = FloodgateApi.getInstance();
            if (api == null || !api.isFloodgatePlayer(player)) return false;
            var form = SimpleForm.builder().title(title).content(body)
                .validResultHandler(result -> answer.accept(result.clickedButtonId()))
                .closedOrInvalidResultHandler(() -> answer.accept(-1));
            buttons.forEach(form::button);
            return api.sendForm(player, form.build());
        }
    }
}
