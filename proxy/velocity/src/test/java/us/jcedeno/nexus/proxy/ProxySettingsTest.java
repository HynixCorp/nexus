package us.jcedeno.nexus.proxy;

import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class ProxySettingsTest {
    @Test void loadsPackagedDefaultsAndEnvironmentOverrides(@TempDir Path dir) throws Exception {
        var config = ProxySettings.load(dir, Map.of("HOSTNAME", "proxy-2", "NEXUS_PLAY_DOMAINS", "PLAY.EXAMPLE.,play.other",
                "NEXUS_SOFT_CAPACITY", "16"));
        assertThat(config.id()).isEqualTo("proxy-2");
        assertThat(config.domains()).containsExactly("play.example", "play.other");
        assertThat(config.softCapacity()).isEqualTo(16);
        assertThatThrownBy(() -> ProxySettings.load(dir, Map.of("NEXUS_LOCATION_REFRESH_SECONDS", "60")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(config.rolesEnabled()).isTrue();
        assertThat(config.rolesRefresh()).isEqualTo(java.time.Duration.ofSeconds(60));
        assertThat(ProxySettings.load(dir, Map.of("NEXUS_ROLES_ENABLED", "false")).rolesEnabled()).isFalse();
        assertThatThrownBy(() -> ProxySettings.load(dir, Map.of("NEXUS_ROLES_REFRESH_SECONDS", "2")))
                .isInstanceOf(IllegalArgumentException.class);
        var messages = Messages.load(dir);
        var text = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        assertThat(text.serialize(messages.get("unknown", "host", "<red>world"))).contains("<red>world");
        assertThat(text.serialize(messages.get("rpc-error", "detail", "quota"))).contains("quota");
    }

    @Test void keepsBrokerCredentialsOutOfDiagnostics(@TempDir Path dir) throws Exception {
        String endpoint = "nats://proxy:p%40ss+word@localhost:4222";
        var options = BrokerOptions.parse(endpoint + ",localhost:4223").build();
        assertThat(options.getServers()).allMatch(uri -> uri.getUserInfo() == null);
        assertThat(new String(options.getPasswordChars())).isEqualTo("p@ss+word");
        assertThat(ProxySettings.load(dir, Map.of("NEXUS_NATS_URL", endpoint)).toString()).doesNotContain("p%40ss");
        assertThatThrownBy(() -> BrokerOptions.parse(endpoint + " bad")).hasNoCause().hasMessageNotContaining("p%40ss");
    }

    @Test void validatesModerationSettingsAndRendersLiteralReasons(@TempDir Path dir) throws Exception {
        var options = ProxySettings.load(dir, Map.of("NEXUS_MODERATION_ENABLED", "true",
                "NEXUS_MODERATION_FAIL_CLOSED", "true", "NEXUS_MODERATION_CACHE_SECONDS", "8",
                "NEXUS_MODERATION_APPEAL_URL", "https://example.test/appeal")).moderation();
        assertThat(options.enabled()).isTrue();
        assertThat(options.failClosed()).isTrue();
        assertThat(options.ttl()).isEqualTo(java.time.Duration.ofSeconds(8));
        assertThatThrownBy(() -> ProxySettings.load(dir, Map.of("NEXUS_MODERATION_APPEAL_URL", "file:///tmp/secret")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProxySettings.load(dir, Map.of("NEXUS_MODERATION_IP_KEY", "YQ==")))
                .isInstanceOf(IllegalArgumentException.class);
        var text = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        assertThat(text.serialize(Messages.load(dir).get("moderation-ban", "reason", "<red>literal")))
                .contains("<red>literal");
    }
}
