package us.jcedeno.nexus.core.text;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarFile;
import java.util.logging.Level;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** Cached per-plugin YAML bundles with locale fallback and shared network styling. */
public final class YamlMessages implements Messages {
    private static final String FALLBACK = "en_US";
    private final Map<java.util.UUID, Locale> overrides = new ConcurrentHashMap<>();
    private final Plugin core;
    private final MiniMessage miniMessage;
    private final Map<String, Plugin> plugins = new LinkedHashMap<>();
    private final Set<String> missing = ConcurrentHashMap.newKeySet();
    private volatile Map<String, Map<String, Map<String, String>>> bundles = Map.of();

    /** Creates the shared Nexus tags and registers the core bundle. */
    public YamlMessages(Plugin core) {
        this.core = core;
        TagResolver colors = TagResolver.builder()
            .tag("primary", Tag.styling(TextColor.color(0x71B2FF)))
            .tag("accent", Tag.styling(TextColor.color(0xBFA2FF)))
            .tag("success", Tag.styling(TextColor.color(0x6CDE9B)))
            .tag("error", Tag.styling(TextColor.color(0xFF747D)))
            .resolver(Placeholder.component("brand", Component.text("Nexus", TextColor.color(0x71B2FF))))
            .build();
        Component prefix = MiniMessage.miniMessage().deserialize("<dark_gray>[</dark_gray><brand><dark_gray>]</dark_gray> ", colors);
        miniMessage = MiniMessage.builder().tags(TagResolver.builder().resolver(TagResolver.standard()).resolver(colors)
            .resolver(Placeholder.component("prefix", prefix)).build()).build();
        registerBundle(core);
    }

    @Override
    public Component parse(String miniMessage, TagResolver... resolvers) {
        return this.miniMessage.deserialize(miniMessage, resolvers);
    }

    /** Applies a saved override or restores automatic selection for this session. */
    public void override(Player player, String tag) {
        var selected = MessageLocales.supported(tag);
        if (selected == null) overrides.remove(player.getUniqueId());
        else overrides.put(player.getUniqueId(), selected);
    }

    @Override
    public Locale locale(Audience audience) {
        if (audience instanceof Player player) {
            Locale choice = overrides.get(player.getUniqueId());
            if (choice != null) return choice;
        }
        return Messages.super.locale(audience);
    }

    @Override
    public Component translate(Audience audience, String key, TagResolver... resolvers) {
        return lookup(locale(audience), key, null, resolvers);
    }

    @Override
    public Component plural(Audience audience, String key, long count, TagResolver... resolvers) {
        var locale = locale(audience);
        return lookup(locale, key, count, MessageLocales.countTags(locale, count, resolvers));
    }

    private Component lookup(Locale locale, String key, Long count, TagResolver... resolvers) {
        Map<String, Map<String, Map<String, String>>> current = bundles;
        int separator = key.indexOf(':');
        String path = separator < 0 ? key : key.substring(separator + 1);
        Iterable<Map<String, Map<String, String>>> candidates = separator < 0 ? current.values()
            : List.of(current.getOrDefault(key.substring(0, separator).toLowerCase(Locale.ROOT), Map.of()));
        var locales = MessageLocales.candidates(locale);
        for (var bundle : candidates) {
            for (String id : locales) {
                var entries = bundle.getOrDefault(id, Map.of());
                String value = count == null ? entries.get(path) : entries.get(path + "." +
                    MessageLocales.cardinal(Locale.forLanguageTag(id.replace('_', '-')), count));
                if (value == null && count != null) value = entries.get(path + ".other");
                if (value != null) return parse(value, resolvers);
            }
        }
        if (missing.add(key)) core.getLogger().warning("Missing translation: " + key);
        return Component.text(key);
    }

    @Override
    public void send(Audience audience, String key, TagResolver... resolvers) {
        audience.sendMessage(translate(audience, key, resolvers));
    }

    @Override
    public synchronized void registerBundle(Plugin plugin) {
        String name = plugin.getName().toLowerCase(Locale.ROOT);
        plugins.put(name, plugin);
        var updated = new LinkedHashMap<>(bundles);
        updated.put(name, load(plugin));
        bundles = java.util.Collections.unmodifiableMap(updated);
    }

    /** Reloads all registered plugin resources and data-folder overrides. */
    public synchronized void reload() {
        var updated = new LinkedHashMap<String, Map<String, Map<String, String>>>();
        plugins.forEach((name, plugin) -> updated.put(name, load(plugin)));
        bundles = java.util.Collections.unmodifiableMap(updated);
    }

    private Map<String, Map<String, String>> load(Plugin plugin) {
        Set<String> locales = new java.util.LinkedHashSet<>();
        locales.add(FALLBACK);
        locales.addAll(MessageLocales.BUNDLES);
        Path lang = plugin.getDataFolder().toPath().resolve("lang");
        try {
            if (Files.isDirectory(lang)) {
                try (var files = Files.list(lang)) {
                    files.filter(Files::isRegularFile).map(file -> file.getFileName().toString()).forEach(name -> addLocale(locales, name));
                }
            }
            var codeSource = plugin.getClass().getProtectionDomain().getCodeSource();
            if (codeSource != null) {
                Path path = Path.of(codeSource.getLocation().toURI());
                if (Files.isRegularFile(path)) {
                    try (var jar = new JarFile(path.toFile())) {
                        jar.stream().map(entry -> entry.getName()).filter(name -> name.startsWith("lang/"))
                            .map(name -> name.substring("lang/".length())).forEach(name -> addLocale(locales, name));
                    }
                } else if (Files.isDirectory(path.resolve("lang"))) {
                    try (var files = Files.list(path.resolve("lang"))) {
                        files.map(file -> file.getFileName().toString()).forEach(name -> addLocale(locales, name));
                    }
                }
            }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Could not enumerate language bundles", e);
        }
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        for (String locale : locales) {
            Map<String, String> messages = new LinkedHashMap<>();
            String filename = locale + ".yml";
            try (var resource = plugin.getResource("lang/" + filename)) {
                if (resource != null) read(new InputStreamReader(resource, StandardCharsets.UTF_8), messages);
            } catch (IOException | InvalidConfigurationException e) {
                plugin.getLogger().log(Level.WARNING, "Could not read bundled language " + filename, e);
            }
            if (plugin == core) {
                try (var resource = core.getResource("nexus-language/lang/" + filename)) {
                    if (resource != null) read(new InputStreamReader(resource, StandardCharsets.UTF_8), messages);
                } catch (IOException | InvalidConfigurationException e) {
                    core.getLogger().log(Level.WARNING, "Could not load language command " + filename, e);
                }
            }
            Path override = lang.resolve(filename);
            if (Files.isRegularFile(override)) {
                try (Reader reader = Files.newBufferedReader(override, StandardCharsets.UTF_8)) {
                    read(reader, messages);
                } catch (IOException | InvalidConfigurationException e) {
                    plugin.getLogger().log(Level.WARNING, "Could not read language override " + filename, e);
                }
            }
            result.put(locale, Map.copyOf(messages));
        }
        return Map.copyOf(result);
    }

    private static void addLocale(Set<String> locales, String filename) {
        if (filename.matches("[a-z]{2,3}(?:_[A-Z]{2})?\\.yml")) locales.add(filename.substring(0, filename.length() - 4));
    }

    private static void read(Reader reader, Map<String, String> messages) throws IOException, InvalidConfigurationException {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(reader);
        yaml.getValues(true).forEach((key, value) -> {
            if (value instanceof String text) messages.put(key, text);
        });
    }
}
