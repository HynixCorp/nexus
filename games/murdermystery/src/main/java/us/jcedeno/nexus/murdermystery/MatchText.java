package us.jcedeno.nexus.murdermystery;

import java.util.Locale;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.core.NexusApi;

record MatchText(NexusApi api) {
    Component text(Player player, String key, TagResolver... tags) {
        return api.messages().translate(player, "nexusmurdermystery:murdermystery." + key, tags);
    }

    void tell(Player player, String key, TagResolver... tags) {
        player.sendMessage(text(player, key, tags));
    }

    void hint(Player player, String key, TagResolver... tags) {
        player.sendActionBar(text(player, key, tags));
    }

    static TagResolver number(String name, long value) {
        return Placeholder.unparsed(name, Long.toString(value));
    }

    static String key(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
