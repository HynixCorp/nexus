package us.jcedeno.nexus.game.assignment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.proto.v1.MatchAssignment;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.PaperExtension;

class MatchAssignmentsTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    @Test void ignoresStaleWrongTargetAndNonMemberPackets() {
        paper.enable(plugin -> {
            var context = new FakeNexusApi.Context("duels", ServerKind.SERVER_KIND_MINIGAME, 32, Optional.empty(), Map.of());
            var received = new ArrayList<MatchAssignments.Arrival>();
            try (var listener = MatchAssignments.listen(plugin, context, "ranked", received::add)) {
                var player = paper.server().addPlayer("Recipient");
                var other = paper.server().addPlayer("OtherPlayer");
                var payload = MatchAssignment.newBuilder().setServerId(context.serverId()).setGameType("duels")
                    .setMode("ranked").setTicketId("ticket").setSequence(4)
                    .addParty(PlayerRef.newBuilder().setUuid(player.getUniqueId().toString()))
                    .addParty(PlayerRef.newBuilder().setUuid(UUID.randomUUID().toString())).build();
                String channel = MatchAssignments.CHANNEL;
                listener.onPluginMessageReceived(channel, other, payload.toByteArray());
                listener.onPluginMessageReceived(channel, player, payload.toBuilder().setMode("casual").setSequence(10).build().toByteArray());
                listener.onPluginMessageReceived(channel, player, payload.toBuilder().setServerId("wrong").setSequence(10).build().toByteArray());
                listener.onPluginMessageReceived(channel, player, payload.toByteArray());
                listener.onPluginMessageReceived(channel, player, payload.toBuilder().setSequence(3).build().toByteArray());
                listener.onPluginMessageReceived(channel, player, payload.toByteArray());
                listener.onPluginMessageReceived(channel, player, payload.toBuilder().setSequence(5).build().toByteArray());
                assertThat(received).extracting(MatchAssignments.Arrival::sequence).containsExactly(4L, 5L);
                assertThat(received.getFirst().party()).hasSize(2).startsWith(player.getUniqueId());
            }
        });
    }
}
