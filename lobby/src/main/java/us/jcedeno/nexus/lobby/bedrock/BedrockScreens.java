package us.jcedeno.nexus.lobby.bedrock;

import java.util.List;
import java.util.Set;
import java.util.function.IntConsumer;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.core.bedrock.PlayerUi;

/** Selects lobby flows with native Bedrock forms and shared Java menu actions. */
public final class BedrockScreens {
    private static final Set<String> MENUS = Set.of("games", "modes", "quests");

    private BedrockScreens() {}

    /** Returns whether a lobby screen should use a native form on Bedrock. */
    public static boolean menu(String id) {
        return MENUS.contains(id);
    }

    /** Returns whether the current connection has been verified as Bedrock. */
    public static boolean isBedrock(Player player) {
        return PlayerUi.isBedrock(player);
    }

    /** Opens a localized purchase review with one submit action and one back action. */
    public static boolean confirm(Player player, Component title, List<Component> body, Component accept,
                                  Component back, IntConsumer response) {
        return PlayerUi.showForm(player, title, body, List.of(accept, back), response);
    }
}
