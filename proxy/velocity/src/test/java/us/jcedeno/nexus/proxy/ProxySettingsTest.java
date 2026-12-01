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
        var messages = Messages.load(dir);
        var text = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        assertThat(text.serialize(messages.get("unknown", "host", "<red>world"))).contains("<red>world");
        assertThat(text.serialize(messages.get("rpc-error", "detail", "quota"))).contains("quota");
    }
}
