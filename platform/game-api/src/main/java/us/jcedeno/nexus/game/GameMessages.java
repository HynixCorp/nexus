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

/** Localized framework text. Game plugins may override framework keys in lang/en_US.yml. */
public final class GameMessages {
    private final Plugin plugin;
    private final us.jcedeno.nexus.core.text.Messages core;
    private final YamlConfiguration fallback;
    private final Map<String, YamlConfiguration> locales = new HashMap<>();

    public GameMessages(Plugin plugin) {
        this.plugin = plugin;
        var api = plugin.getServer().getServicesManager().load(us.jcedeno.nexus.core.NexusApi.class);
        core = api == null ? null : api.messages();
        fallback = read(plugin.getResource("nexus-game/lang/en_US.yml"));
    }

    private static YamlConfiguration read(InputStream stream) {
        if (stream == null) return new YamlConfiguration();
        try (var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            return YamlConfiguration.loadConfiguration(reader);
        } catch (java.io.IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }
    }

    private YamlConfiguration language(String locale) {
        return locales.computeIfAbsent(locale, id -> read(plugin.getResource("lang/" + id + ".yml")));
    }

    public Component text(Audience audience, String key, TagResolver... values) {
        String locale = audience instanceof Player player ? player.locale().toString() : "en_US";
        String defaultText = language("en_US").getString(key, fallback.getString(key, key));
        String template = language(locale).getString(key, defaultText);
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
