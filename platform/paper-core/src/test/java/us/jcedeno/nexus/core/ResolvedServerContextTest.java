package us.jcedeno.nexus.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Properties;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.core.status.ResolvedServerContext;
import us.jcedeno.nexus.proto.v1.ServerIdentity;
import us.jcedeno.nexus.proto.v1.ServerKind;

class ResolvedServerContextTest {
    @Test
    void fillsMissingFieldsAndMergesSettingsInPrecedenceOrder() {
        Properties properties = new Properties();
        properties.setProperty("nexus.settings", "{\"keep\":true,\"teams.size\":1,\"map\":\"default\"}");
        properties.setProperty("nexus.serverId", "properties");
        properties.setProperty("nexus.region", "local");
        Map<String, String> environment = Map.of(
            "NEXUS_SERVER_ID", "pod-a", "NEXUS_SERVER_KIND", "custom-game", "NEXUS_GAME_TYPE", "uhc",
            "NEXUS_SETTINGS", "{\"teams.size\":2,\"map\":\"env\"}", "NEXUS_MAX_PLAYERS", "32");
        ServerIdentity agent = ServerIdentity.newBuilder().setDisplayName("Friday UHC").putSettings("map", "agent").build();

        var context = ResolvedServerContext.resolve(agent, environment, properties, 20, Logger.getAnonymousLogger());

        assertThat(context.serverId()).isEqualTo("pod-a");
        assertThat(context.kind()).isEqualTo(ServerKind.SERVER_KIND_CUSTOM_GAME);
        assertThat(context.gameType()).isEqualTo("uhc");
        assertThat(context.region()).isEqualTo("local");
        assertThat(context.displayName()).isEqualTo("Friday UHC");
        assertThat(context.maxPlayers()).isEqualTo(32);
        assertThat(context.intSetting("teams.size", 1)).isEqualTo(2);
        assertThat(context.settings()).containsEntry("keep", "true").containsEntry("map", "agent");
    }

    @Test
    void usesLocalIdentityWhenNoProcessConfigIsPresent() {
        var context = ResolvedServerContext.resolve(ServerIdentity.getDefaultInstance(), Map.of(), new Properties(), 18,
            Logger.getAnonymousLogger());
        assertThat(context.serverId()).isEqualTo("local-dev");
        assertThat(context.kind()).isEqualTo(ServerKind.SERVER_KIND_LOBBY);
        assertThat(context.ownerUuid()).isEmpty();
        assertThat(context.maxPlayers()).isEqualTo(18);
    }

    @Test
    void keepsScalarAndStructuredSettingsAvailableAsStrings() {
        var properties = new Properties();
        properties.setProperty("nexus.settings", """
            {"number":2.5e2,"enabled":true,"label":"Cove","items":["a",null],"object":{"key":"value"},"unset":null}
            """);
        var context = ResolvedServerContext.resolve(ServerIdentity.getDefaultInstance(), Map.of("NEXUS_SETTINGS", "[]"),
            properties, 8, Logger.getAnonymousLogger());

        assertThat(context.settings()).containsExactlyInAnyOrderEntriesOf(Map.of(
            "number", "250", "enabled", "true", "label", "Cove", "items", "[\"a\",null]",
            "object", "{\"key\":\"value\"}", "unset", "null"));
    }
}
