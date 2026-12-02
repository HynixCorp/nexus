package us.jcedeno.nexus.proxy.assignment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.ServerInfo;
import java.net.InetSocketAddress;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import us.jcedeno.nexus.proto.v1.MatchAssignment;
import us.jcedeno.nexus.proto.v1.PlayerRef;

class AssignmentChannelTest {
    private static final MinecraftChannelIdentifier CHANNEL = MinecraftChannelIdentifier.from("nexus:assignment");

    @Test void consumesClientForgeryBeforeVelocityForwardsIt() {
        var player = mock(Player.class);
        var backend = mock(ServerConnection.class);
        var channel = new AssignmentChannel();
        var forged = new PluginMessageEvent(player, backend, CHANNEL, new byte[]{1, 2});
        channel.onPluginMessage(forged);
        assertThat(forged.getResult().isAllowed()).isFalse();

        var unrelated = new PluginMessageEvent(player, backend, MinecraftChannelIdentifier.from("nexus:other"), new byte[0]);
        channel.onPluginMessage(unrelated);
        assertThat(unrelated.getResult().isAllowed()).isTrue();
    }

    @Test void sendsCompletePartyOnlyToItsBackendRecipientsAndSequencesEachDelivery() throws Exception {
        var backend = mock(ServerConnection.class);
        var player = mock(Player.class);
        UUID member = UUID.randomUUID();
        when(backend.getPlayer()).thenReturn(player);
        when(backend.getServerInfo()).thenReturn(new ServerInfo("duels-01", new InetSocketAddress("localhost", 25565)));
        when(player.getUniqueId()).thenReturn(member);
        var assignment = MatchAssignment.newBuilder().setGameType("duels").setMode("ranked").setTicketId("ticket")
            .setServerId("duels-01").addParty(PlayerRef.newBuilder().setUuid(member.toString()))
            .addParty(PlayerRef.newBuilder().setUuid(UUID.randomUUID().toString())).build();
        var channel = new AssignmentChannel();
        channel.deliver(backend, assignment.toBuilder().setServerId("wrong").build());
        channel.deliver(backend, assignment.toBuilder().removeParty(0).build());
        verify(backend, never()).sendPluginMessage(any(), any(byte[].class));

        channel.deliver(backend, assignment);
        channel.deliver(backend, assignment);
        var bytes = ArgumentCaptor.forClass(byte[].class);
        verify(backend, times(2)).sendPluginMessage(eq(CHANNEL), bytes.capture());
        var first = MatchAssignment.parseFrom(bytes.getAllValues().getFirst());
        var second = MatchAssignment.parseFrom(bytes.getAllValues().getLast());
        assertThat(first.getPartyList()).isEqualTo(assignment.getPartyList());
        assertThat(second.getSequence()).isGreaterThan(first.getSequence());
    }
}
