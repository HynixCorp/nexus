package us.jcedeno.nexus.proxy.bedrock;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.proto.v1.Server;
import us.jcedeno.nexus.proto.v1.ServerKind;

class BedrockPlayersTest {
    private final UUID java = UUID.fromString("49302df4-1fb4-41d7-a570-cf7dbfe063f9");
    private final UUID bedrock = UUID.fromString("00000000-0000-0000-0009-01f328ef7a12");

    @Test
    void globalLinkUsesJavaIdentityWhileRetainingOriginalUuidForBans() {
        assertThat(BedrockPlayers.moderationIds(java, bedrock)).containsExactly(java, bedrock);
        assertThat(BedrockPlayers.moderationIds(bedrock, bedrock)).containsExactly(bedrock);
        assertThat(BedrockPlayers.moderationIds(java, null)).containsExactly(java);
    }

    @Test
    void mappedServerPolicyDefaultsRankedToJavaOnly() {
        var game = Server.newBuilder().setKind(ServerKind.SERVER_KIND_MINIGAME);
        assertThat(BedrockAdmission.allows(game.setFleet("duels-casual").build())).isTrue();
        assertThat(BedrockAdmission.allows(game.setFleet("duels-ranked").build())).isFalse();
        assertThat(BedrockAdmission.allows(game.putSettings("bedrock.allowed", "true").build())).isTrue();
        assertThat(BedrockAdmission.allows(game.setFleet("duels-casual").putSettings("bedrock.allowed", "false").build())).isFalse();
    }
}
