package us.jcedeno.nexus.duels;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.game.GameMessages;

final class DuelText {
    private final GameMessages messages;

    DuelText(Plugin plugin) { messages = new GameMessages(plugin); }

    Component text(Player player, String key, Object... values) {
        var tags = new TagResolver[values.length / 2];
        for (int i = 0; i < tags.length; i++) tags[i] = Placeholder.unparsed((String) values[2 * i], String.valueOf(values[2 * i + 1]));
        return messages.text(player, "duels." + key, tags);
    }

    void tell(Player player, String key, Object... values) { player.sendMessage(text(player, key, values)); }
}
