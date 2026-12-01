package us.jcedeno.nexus.core.status;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.connection.PlayerLoginConnection;
import io.papermc.paper.event.connection.PlayerConnectionValidateLoginEvent;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import us.jcedeno.nexus.client.AgentClient;
import us.jcedeno.nexus.proto.v1.HeartbeatResponse;
import us.jcedeno.nexus.proto.v1.InstanceHeartbeat;
import us.jcedeno.nexus.proto.v1.ServerIdentity;

class DrainAdmissionsTest {
    @Test
    void acknowledgesDrainOnlyAfterPendingConnectionsJoinOrDisconnect() {
        var logger = Logger.getAnonymousLogger();
        var context = ResolvedServerContext.resolve(ServerIdentity.getDefaultInstance(), Map.of(), new Properties(), 8, logger);
        var agent = mock(AgentClient.class);
        var drain = CompletableFuture.completedFuture(HeartbeatResponse.newBuilder().setDrainRequested(true).build());
        var clear = CompletableFuture.completedFuture(HeartbeatResponse.getDefaultInstance());
        when(agent.heartbeat(any())).thenReturn(drain).thenReturn(drain).thenReturn(drain).thenReturn(clear);
        var server = mock(Server.class);
        var plugin = mock(Plugin.class);
        var manager = mock(PluginManager.class);
        when(plugin.getServer()).thenReturn(server);
        when(server.getPluginManager()).thenReturn(manager);
        when(server.getTPS()).thenReturn(new double[] {20});
        var heartbeat = new HeartbeatStatus(() -> context, agent, logger);
        var denial = Component.text("Draining");
        heartbeat.installAdmissionGate(plugin, denial);
        var capturedListener = ArgumentCaptor.forClass(Listener.class);
        verify(manager).registerEvents(capturedListener.capture(), eq(plugin));
        var admissions = (DrainAdmissions) capturedListener.getValue();

        var joined = new InetSocketAddress("127.0.0.1", 10001);
        admissions.onPreLogin(preLogin(joined));
        var disconnected = preLogin(new InetSocketAddress("127.0.0.1", 10002));
        admissions.onPreLogin(disconnected);
        heartbeat.heartbeat(server);
        var rejected = mock(AsyncPlayerPreLoginEvent.class);
        admissions.onPreLogin(rejected);
        verify(rejected).disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, denial);
        var validation = mock(PlayerConnectionValidateLoginEvent.class);
        admissions.onValidateLogin(validation);
        verify(validation).kickMessage(denial);

        // Other metadata writers cannot spoof the acknowledgment while a login is in flight.
        heartbeat.metadata("nexus.drainClosed", "true");
        heartbeat.heartbeat(server);
        var join = mock(PlayerJoinEvent.class);
        var player = mock(Player.class);
        var playerConnection = mock(PlayerGameConnection.class);
        when(join.getPlayer()).thenReturn(player);
        when(player.getConnection()).thenReturn(playerConnection);
        when(playerConnection.getAddress()).thenReturn(joined);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getName()).thenReturn("Player");
        when(server.getOnlinePlayers()).thenAnswer(ignored -> List.of(player));
        admissions.onJoin(join);
        heartbeat.heartbeat(server);
        when(disconnected.getConnection().isConnected()).thenReturn(false);
        heartbeat.heartbeat(server);

        var reopened = preLogin(new InetSocketAddress("127.0.0.1", 10003));
        admissions.onPreLogin(reopened);
        verify(reopened, never()).disallow(any(AsyncPlayerPreLoginEvent.Result.class), any(Component.class));
        heartbeat.heartbeat(server);
        var capturedHeartbeats = ArgumentCaptor.forClass(InstanceHeartbeat.class);
        verify(agent, times(5)).heartbeat(capturedHeartbeats.capture());
        var snapshots = capturedHeartbeats.getAllValues();
        assertThat(snapshots).extracting(InstanceHeartbeat::getOpenSlots).containsExactly(8, 0, 0, 0, 7);
        assertThat(snapshots.get(0).getMetadataMap()).doesNotContainKey("nexus.drainClosed");
        assertThat(snapshots.get(1).getMetadataMap()).doesNotContainKey("nexus.drainClosed");
        assertThat(snapshots.get(2).getMetadataMap()).doesNotContainKey("nexus.drainClosed");
        assertThat(snapshots.get(3).getMetadataMap()).containsEntry("nexus.drainClosed", "true");
        assertThat(snapshots.get(3).getPlayersCount()).isEqualTo(1);
        assertThat(snapshots.get(4).getMetadataMap()).doesNotContainKey("nexus.drainClosed");
    }

    private static AsyncPlayerPreLoginEvent preLogin(InetSocketAddress address) {
        var event = mock(AsyncPlayerPreLoginEvent.class);
        var connection = mock(PlayerLoginConnection.class);
        when(event.getConnection()).thenReturn(connection);
        when(connection.getAddress()).thenReturn(address);
        when(connection.isConnected()).thenReturn(true);
        return event;
    }
}
