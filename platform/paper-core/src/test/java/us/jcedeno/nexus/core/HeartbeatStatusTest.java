package us.jcedeno.nexus.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import us.jcedeno.nexus.client.AgentClient;
import us.jcedeno.nexus.core.status.HeartbeatStatus;
import us.jcedeno.nexus.core.status.ResolvedServerContext;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.HeartbeatResponse;
import us.jcedeno.nexus.proto.v1.InstanceHeartbeat;
import us.jcedeno.nexus.proto.v1.ServerIdentity;

class HeartbeatStatusTest {
    @Test
    void sendsServerSnapshotAndRestoresSlotsAfterDrainIsCleared() {
        var logger = mock(Logger.class);
        var context = ResolvedServerContext.resolve(ServerIdentity.getDefaultInstance(),
            Map.of("NEXUS_GAME_TYPE", "skywars"), new Properties(), 8, logger);
        AgentClient agent = mock(AgentClient.class);
        var ack = new CompletableFuture<HeartbeatResponse>();
        var cleared = new CompletableFuture<HeartbeatResponse>();
        when(agent.heartbeat(any())).thenReturn(ack).thenReturn(cleared)
            .thenReturn(CompletableFuture.completedFuture(HeartbeatResponse.getDefaultInstance()));
        Server server = mock(Server.class);
        Player player = mock(Player.class);
        UUID id = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(id);
        when(player.getName()).thenReturn("Player");
        when(server.getOnlinePlayers()).thenAnswer(ignored -> List.of(player));
        when(server.getTPS()).thenReturn(new double[] {19.7, 20.0, 20.0});
        when(server.getAverageTickTime()).thenReturn(33.5);

        var status = new HeartbeatStatus(() -> context, agent, logger);
        status.openSlots(5);
        status.metadata("map", "Cove");
        status.heartbeat(server);
        status.heartbeat(server);
        var captured = ArgumentCaptor.forClass(InstanceHeartbeat.class);
        verify(agent).heartbeat(captured.capture());
        assertThat(captured.getValue().getOpenSlots()).isEqualTo(5);
        assertThat(captured.getValue().getGameState()).isEqualTo(GameState.GAME_STATE_WAITING);
        assertThat(captured.getValue().getMaxPlayers()).isEqualTo(8);
        assertThat(captured.getValue().getTps()).isEqualTo(19.7);
        assertThat(captured.getValue().getMspt()).isEqualTo(33.5);
        assertThat(captured.getValue().getPlayers(0).getUuid()).isEqualTo(id.toString());
        assertThat(captured.getValue().getMetadataMap()).containsEntry("map", "Cove");

        ack.complete(HeartbeatResponse.newBuilder().setDrainRequested(true).build());

        assertThat(status.drainRequested()).isTrue();
        assertThat(status.advertisedSlots(1)).isZero();

        status.heartbeat(server);
        cleared.complete(HeartbeatResponse.getDefaultInstance());

        assertThat(status.drainRequested()).isFalse();
        assertThat(status.advertisedSlots(1)).isEqualTo(5);
        status.heartbeat(server);

        var heartbeats = ArgumentCaptor.forClass(InstanceHeartbeat.class);
        verify(agent, times(3)).heartbeat(heartbeats.capture());
        assertThat(heartbeats.getAllValues()).extracting(InstanceHeartbeat::getOpenSlots).containsExactly(5, 0, 5);
        verify(logger).info("The Nexus agent requested a drain");
        verify(logger).info("The Nexus agent cleared the drain request");
    }
}
