package us.jcedeno.nexus.game;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.core.text.MessageLocales;

/** Localized framework text. Game plugins may override framework keys in lang/en_US.yml. */
public final class GameMessages {
    private final Plugin plugin;
    private final us.jcedeno.nexus.core.text.Messages core;
    private final Map<String, YamlConfiguration> framework = new HashMap<>();
    private final Map<String, YamlConfiguration> locales = new HashMap<>();

    public GameMessages(Plugin plugin) {
        this.plugin = plugin;
        var api = plugin.getServer().getServicesManager().load(us.jcedeno.nexus.core.NexusApi.class);
        core = api == null ? null : api.messages();
    }

    private static YamlConfiguration read(InputStream stream) {
        if (stream == null) return new YamlConfiguration();
        try (var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            return YamlConfiguration.loadConfiguration(reader);
        } catch (java.io.IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }
    }

    private String template(Map<String, YamlConfiguration> bundles, String folder, List<String> candidates, String key) {
        for (String id : candidates) {
            var yaml = bundles.computeIfAbsent(id, locale -> read(plugin.getResource(folder + locale + ".yml")));
            String value = yaml.getString(key);
            if (value != null) return value;
        }
        return null;
    }

    /** Selects the game-specific template before consulting the framework defaults. */
    public Component text(Audience audience, String key, TagResolver... values) {
        Locale locale = core == null ? (audience instanceof Player p ? p.locale() : Locale.US) : core.locale(audience);
        List<String> candidates = MessageLocales.candidates(locale);
        String template = template(locales, "lang/", candidates, key);
        if (template == null) template = template(framework, "nexus-game/lang/", candidates, key);
        if (template == null) template = key;
        return core == null ? MiniMessage.miniMessage().deserialize(template, values) : core.parse(template, values);
    }

    public void broadcast(String key, TagResolver... values) {
        for (Player player : plugin.getServer().getOnlinePlayers())
            player.sendMessage(text(player, "game.prefix").append(text(player, key, values)));
    }

    public void death(String victim, Optional<String> killer) {
        broadcast(killer.isPresent() ? "game.killed" : "game.eliminated",
            Placeholder.unparsed("victim", victim), Placeholder.unparsed("killer", killer.orElse("")));
    }
}
