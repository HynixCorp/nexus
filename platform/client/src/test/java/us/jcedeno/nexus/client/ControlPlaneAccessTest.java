package us.jcedeno.nexus.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ControlPlaneAccessTest {
    @Test void theAgentRelayNeedsNoToken() {
        var access = ControlPlaneAccess.fromEnvironment(Map.of(
            "NEXUS_CONTROLPLANE_URL", "http://127.0.0.1:9100", "NEXUS_TOKEN", "stale-token"));
        assertThat(access.relayed()).isTrue();
        assertThat(access.token()).isEmpty();
        assertThat(access.authorized()).isTrue();
    }

    @Test void aDirectEndpointNeedsAToken() {
        var direct = ControlPlaneAccess.fromEnvironment(Map.of(
            "NEXUS_CONTROLPLANE_URL", "http://nexus-controlplane:8080", "NEXUS_TOKEN", " lobby-token "));
        assertThat(direct.relayed()).isFalse();
        assertThat(direct.token()).isEqualTo("lobby-token");
        assertThat(direct.authorized()).isTrue();
        var missing = ControlPlaneAccess.fromEnvironment(Map.of("NEXUS_CONTROLPLANE_URL", "http://nexus-controlplane:8080"));
        assertThat(missing.authorized()).isFalse();
    }

    @Test void standaloneDefaultsAreUnchanged() {
        var access = ControlPlaneAccess.fromEnvironment(Map.of());
        assertThat(access.url()).isEqualTo(URI.create(ControlPlaneAccess.DEFAULT_URL));
        assertThat(access.relayed()).isFalse();
        assertThat(access.authorized()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
        "http://127.0.0.1:9100, http://127.0.0.1:9100, true",
        "http://localhost:9100, http://127.0.0.1:9100, true",
        "http://127.0.0.1:9100/, http://127.0.0.1:9100, true",
        "http://127.0.0.1:8080, http://127.0.0.1:9100, false",
        "http://10.0.0.5:9100, http://127.0.0.1:9100, false",
        "http://127.0.0.1:9100, http://10.0.0.5:9100, false",
        "https://127.0.0.1:9100, http://127.0.0.1:9100, false",
    })
    void recognizesOnlyTheLoopbackAgentListener(String controlPlane, String agent, boolean relay) {
        assertThat(ControlPlaneAccess.isAgentRelay(URI.create(controlPlane), URI.create(agent))).isEqualTo(relay);
    }

    @Test void followsAConfiguredAgentUrl() {
        var access = ControlPlaneAccess.fromEnvironment(Map.of(
            "NEXUS_CONTROLPLANE_URL", "http://127.0.0.1:9200", "NEXUS_AGENT_URL", "http://127.0.0.1:9200"));
        assertThat(access.relayed()).isTrue();
    }
}
