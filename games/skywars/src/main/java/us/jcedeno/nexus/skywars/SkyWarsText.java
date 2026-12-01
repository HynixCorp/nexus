package us.jcedeno.nexus.skywars;

import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import us.jcedeno.nexus.core.NexusApi;

/** Localized SkyWars strings with escaped player names and dynamic numbers. */
final class SkyWarsText {
    private SkyWarsText() {}

    static Component text(NexusApi api, Audience audience, String key, TagResolver... values) {
        return api.messages().translate(audience, "nexusskywars:skywars." + key, values);
    }

    static TagResolver number(String tag, long number) {
        return Placeholder.unparsed(tag, Long.toString(number));
    }
}
