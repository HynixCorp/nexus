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
    /** Returns the preferred locale for this audience, including an explicit network override. */
    default java.util.Locale locale(Audience audience) {
        return audience instanceof org.bukkit.entity.Player player ? player.locale() : java.util.Locale.US;
    }

    /** Looks up an integer cardinal form and supplies the literal, localized count as {@code <count>}. */
    default Component plural(Audience audience, String key, long count, TagResolver... resolvers) {
        var locale = locale(audience);
        return translate(audience, key + "." + MessageLocales.cardinal(locale, count),
            MessageLocales.countTags(locale, count, resolvers));
    }

    Component parse(String miniMessage, TagResolver... resolvers);
    Component translate(Audience audience, String key, TagResolver... resolvers);
    void send(Audience audience, String key, TagResolver... resolvers);
    void registerBundle(org.bukkit.plugin.Plugin plugin);
}
