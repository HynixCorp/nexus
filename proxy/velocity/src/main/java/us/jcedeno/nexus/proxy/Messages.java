package us.jcedeno.nexus.proxy;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentLike;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

/** MiniMessage templates with literal substitutions for usernames, slugs and server metadata. */
record Messages(Map<String, String> templates, Map<String, Messages> languages) {
    static Messages load(Path dir) throws IOException {
        var english = read(dir, "en_US", Map.of());
        var languages = new HashMap<String, Messages>();
        for (String id : java.util.List.of("es_ES", "pt_BR", "fr_FR", "de_DE")) {
            if (Messages.class.getResource("/lang/" + id + ".yml") == null) continue;
            languages.put(id.substring(0, 2), new Messages(read(dir, id, english), Map.of()));
        }
        return new Messages(english, Map.copyOf(languages));
    }

    Messages forSource(com.velocitypowered.api.command.CommandSource source) {
        var locale = source instanceof com.velocitypowered.api.proxy.Player player ? player.getEffectiveLocale() : null;
        return locale == null ? this : languages.getOrDefault(locale.getLanguage(), this);
    }

    private static Map<String, String> read(Path dir, String id, Map<String, String> fallback) throws IOException {
        String path = "lang/" + id + ".yml";
        var file = ProxySettings.install(dir, path);
        var values = new HashMap<>(fallback);
        var defaults = YamlConfigurationLoader.builder().source(() -> new java.io.BufferedReader(new InputStreamReader(
                java.util.Objects.requireNonNull(Messages.class.getResourceAsStream("/" + path)), StandardCharsets.UTF_8))).build().load();
        defaults.childrenMap().forEach((key, node) -> values.put(key.toString(), node.getString("")));
        YamlConfigurationLoader.builder().path(file).build().load().childrenMap()
                .forEach((key, node) -> values.put(key.toString(), node.getString("")));
        return Map.copyOf(values);
    }

    Component get(String key, String... pairs) {
        return get(key, Map.of(), pairs);
    }

    /**
     * Renders a template with literal text placeholders and component placeholders, such as a username that
     * shows the player's UUID on hover.
     */
    Component get(String key, Map<String, ? extends ComponentLike> components, String... pairs) {
        TagResolver.Builder tags = TagResolver.builder();
        for (int i = 0; i < pairs.length; i += 2) tags.resolver(Placeholder.unparsed(pairs[i], pairs[i + 1]));
        components.forEach((name, value) -> tags.resolver(Placeholder.component(name, value)));
        return MiniMessage.miniMessage().deserialize(java.util.Objects.requireNonNull(templates.get(key), key), tags.build());
    }

    Component remote(String markup) { return MiniMessage.miniMessage().deserialize(markup); }
}
