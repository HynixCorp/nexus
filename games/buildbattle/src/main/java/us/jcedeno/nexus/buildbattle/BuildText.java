package us.jcedeno.nexus.buildbattle;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.core.NexusApi;

/** Translates game strings and escapes values used in MiniMessage templates. */
record BuildText(NexusApi api) {
    Component text(Player player, String key, TagResolver... values) {
        return api.messages().translate(player, "nexusbuildbattle:buildbattle." + key, values);
    }

    void tell(Player player, String key, TagResolver... values) {
        player.sendMessage(text(player, key, values));
    }

    static TagResolver number(String key, long value) {
        return Placeholder.unparsed(key, Long.toString(value));
    }
}
