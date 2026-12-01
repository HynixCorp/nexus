package us.jcedeno.nexus.core.text;

import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;

/**
 * MiniMessage + translation helper. Bundles live in {@code lang/<locale>.yml} in each plugin's
 * resources (register with {@link #registerBundle}); keys are looked up by the audience's locale,
 * falling back to en_US. Network-wide tags: {@code <brand>}, {@code <primary>}, {@code <accent>},
 * {@code <prefix>}.
 */
public interface Messages {
    Component parse(String miniMessage, TagResolver... resolvers);
    Component translate(Audience audience, String key, TagResolver... resolvers);
    void send(Audience audience, String key, TagResolver... resolvers);
    void registerBundle(org.bukkit.plugin.Plugin plugin);
}
