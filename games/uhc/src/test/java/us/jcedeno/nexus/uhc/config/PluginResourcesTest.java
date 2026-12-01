package us.jcedeno.nexus.uhc.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

class PluginResourcesTest {
    @Test
    void descriptorAndAllHostRuleLabelsAreReadable() throws Exception {
        assertThat(load("/paper-plugin.yml").getString("main")).isEqualTo("us.jcedeno.nexus.uhc.UhcPlugin");
        var lang = load("/lang/en_US.yml");
        for (Rule rule : Rule.values()) {
            assertThat(lang.getString("uhc.rule." + rule.key())).isNotBlank();
        }
    }

    private static YamlConfiguration load(String resource) throws Exception {
        var yaml = new YamlConfiguration();
        try (var reader = new InputStreamReader(Objects.requireNonNull(PluginResourcesTest.class
                .getResourceAsStream(resource)), StandardCharsets.UTF_8)) {
            yaml.load(reader);
        }
        return yaml;
    }
}
