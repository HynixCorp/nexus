package us.jcedeno.nexus.uhc.config;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import org.bukkit.configuration.file.YamlConfiguration;

/** Real bundled settings for tests of UHC rule consumers. */
public final class SettingsFixtures {
    private SettingsFixtures() {}

    public static YamlConfiguration yaml() {
        var stream = Objects.requireNonNull(SettingsFixtures.class.getResourceAsStream("/config.yml"));
        return YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8));
    }

    public static UhcSettings rules(Map<String, String> overrides) {
        return UhcSettings.load(yaml(), overrides, 100, warning -> { throw new AssertionError(warning); });
    }
}
