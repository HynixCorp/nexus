package us.jcedeno.nexus.uhc.ui;

import java.util.ArrayList;
import java.util.List;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import us.jcedeno.nexus.core.text.Messages;

/** Translation helpers that keep command text and player names out of MiniMessage parsing. */
public record UhcText(Messages messages) {
    /** Resolves an UHC translation with alternating string names and safe values. */
    public Component get(Audience audience, String key, Object... values) {
        List<TagResolver> tags = new ArrayList<>();
        for (int i = 0; i < values.length; i += 2) {
            String name = (String) values[i];
            Object value = values[i + 1];
            tags.add(value instanceof Component component ? Placeholder.component(name, component)
                    : Placeholder.unparsed(name, String.valueOf(value)));
        }
        return messages.translate(audience, "uhc." + key, tags.toArray(TagResolver[]::new));
    }

    /** Sends an UHC translation to one audience. */
    public void send(Audience audience, String key, Object... values) { audience.sendMessage(get(audience, key, values)); }

    /** Sends a translated message to each currently online player. */
    public void broadcast(String key, Object... values) {
        Bukkit.getOnlinePlayers().forEach(player -> send(player, key, values));
    }

    /** Parses trusted scenario descriptions from bundled resources. */
    public Component parse(String value) { return messages.parse(value); }
}
