package us.jcedeno.nexus.game;

import java.util.Map;
import java.util.Objects;
import org.bukkit.configuration.ConfigurationSection;
import us.jcedeno.nexus.core.NexusApi;

/** Per-server string settings over the game's YAML configuration and framework defaults. */
public record GameSettings(Map<String, String> overrides, ConfigurationSection defaults) {
    private static final ConfigurationSection FRAMEWORK = loadDefaults();

    private static ConfigurationSection loadDefaults() {
        var stream = GameSettings.class.getResourceAsStream("/nexus-game/defaults.yml");
        try (var reader = new java.io.InputStreamReader(Objects.requireNonNull(stream), java.nio.charset.StandardCharsets.UTF_8)) {
            return org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(reader);
        } catch (java.io.IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
    }

    public GameSettings {
        overrides = Map.copyOf(overrides);
        Objects.requireNonNull(defaults);
    }

    public static GameSettings of(GameSession session) {
        var core = session.plugin().getServer().getServicesManager().load(NexusApi.class);
        return new GameSettings(core == null ? Map.of() : core.context().settings(), session.plugin().getConfig());
    }

    public String string(String key, String fallback) {
        return overrides.getOrDefault(key, defaults.getString(key, FRAMEWORK.getString(key, fallback)));
    }

    public int integer(String key, int fallback, int min, int max) {
        try {
            return Math.clamp(Integer.parseInt(string(key, Integer.toString(fallback))), min, max);
        } catch (NumberFormatException ignored) {
            return Math.clamp(fallback, min, max);
        }
    }

    public boolean bool(String key, boolean fallback) {
        return switch (string(key, Boolean.toString(fallback)).toLowerCase(java.util.Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> fallback;
        };
    }
}
