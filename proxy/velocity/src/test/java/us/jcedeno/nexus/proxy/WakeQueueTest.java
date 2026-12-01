package us.jcedeno.nexus.proxy;

import com.velocitypowered.api.proxy.ConnectionRequestBuilder;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.bossbar.BossBar;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import us.jcedeno.nexus.proto.v1.*;
import static org.mockito.Mockito.*;
import static us.jcedeno.nexus.proto.v1.ServerPhase.*;

class WakeQueueTest {
    @Test void deliversOneTransferAfterStagingEvenIfReadyArrivesWhileLeavingAnotherServer(@TempDir Path dir) throws Exception {
        var player = mock(Player.class);
        var current = mock(ServerConnection.class);
        when(player.isActive()).thenReturn(true);
        when(player.getCurrentServer()).thenReturn(Optional.of(current));
        var registry = mock(ServerRegistry.class);
        var queue = new WakeQueue(registry);
        var config = ProxySettings.load(dir, Map.of());
        var lang = Messages.load(dir);
        Server sleeping = RoutingTest.server("target", SERVER_PHASE_HIBERNATED, 0, 10);
        queue.begin(player, "target.play.example", ResolveHostResponse.newBuilder().setServer(sleeping).build(), config, lang, false);
        var target = mock(RegisteredServer.class);
        var connection = mock(ConnectionRequestBuilder.class);
        var result = mock(ConnectionRequestBuilder.Result.class);
        when(result.isSuccessful()).thenReturn(true);
        when(connection.connect()).thenReturn(CompletableFuture.completedFuture(result));
        when(player.createConnectionRequest(target)).thenReturn(connection);
        when(registry.ready("target")).thenReturn(Optional.of(target));
        queue.lifecycle(ServerLifecycleEvent.newBuilder().setServer(sleeping.toBuilder().setPhase(SERVER_PHASE_READY)).build(), lang);
        queue.tick(lang);
        verify(player, never()).showBossBar(any(BossBar.class));
        verify(connection, never()).connect();
        queue.arrived(player, lang);
        queue.tick(lang);
        verify(player).showBossBar(any(BossBar.class));
        verify(player).hideBossBar(any(BossBar.class));
        verify(connection).connect();
    }
}
