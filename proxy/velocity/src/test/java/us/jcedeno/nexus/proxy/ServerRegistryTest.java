package us.jcedeno.nexus.proxy;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import us.jcedeno.nexus.client.ControlPlaneClient;
import us.jcedeno.nexus.client.testing.FakeNexusEvents;
import us.jcedeno.nexus.proto.v1.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static us.jcedeno.nexus.proto.v1.ServerPhase.*;

class ServerRegistryTest {
    private final Map<String, RegisteredServer> handles = new HashMap<>();
    private final ProxyServer proxy = mock(ProxyServer.class);
    private final ControlPlaneClient api = mock(ControlPlaneClient.class);
    private final ServerRegistry registry = new ServerRegistry(proxy, api, new FakeNexusEvents(),
            LoggerFactory.getLogger(ServerRegistryTest.class));
    private final Server a = RoutingTest.server("a", SERVER_PHASE_READY, 0, 10);

    @BeforeEach void velocityRegistration() {
        when(proxy.getServer(anyString())).thenAnswer(i -> Optional.ofNullable(handles.get(i.getArgument(0, String.class))));
        when(proxy.registerServer(any())).thenAnswer(i -> {
            ServerInfo info = i.getArgument(0);
            var handle = handle(info);
            if (handles.putIfAbsent(info.getName(), handle) != null) throw new IllegalStateException("Registered twice");
            return handle;
        });
        when(proxy.createRawRegisteredServer(any())).thenAnswer(i -> handle(i.getArgument(0)));
        doAnswer(i -> {
            handles.remove(i.getArgument(0, ServerInfo.class).getName());
            return null;
        }).when(proxy).unregisterServer(any());
    }

    private static RegisteredServer handle(ServerInfo info) {
        var handle = mock(RegisteredServer.class);
        when(handle.getServerInfo()).thenReturn(info);
        return handle;
    }

    @Test void lifecycleDuringPaginatedSnapshotWins() {
        var pageTwo = new CompletableFuture<ListServersResponse>();
        when(api.listServers(any())).thenAnswer(i -> {
            ListServersRequest req = i.getArgument(0);
            assertThat(req.getPhasesList()).containsExactly(SERVER_PHASE_READY, SERVER_PHASE_DRAINING);
            if (req.getPage().getPageToken().isEmpty()) return CompletableFuture.completedFuture(
                    ListServersResponse.newBuilder().addServers(a).setNextPageToken("second").build());
            return pageTwo;
        });
        var initial = registry.reconcile();
        registry.lifecycle(event(a, "deleted"));
        var b = a.toBuilder().setId("b").build();
        registry.lifecycle(event(b, "updated"));
        pageTwo.complete(ListServersResponse.getDefaultInstance());
        initial.join();
        assertThat(handles).containsOnlyKeys("b");
        assertThat(registry.resolved(a)).isEmpty();
    }

    @Test void incompleteSnapshotCannotRemoveExistingRegistrations() {
        registry.lifecycle(event(a, "updated"));
        when(api.listServers(any())).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("unavailable")));
        assertThatThrownBy(() -> registry.reconcile().join()).hasRootCauseMessage("unavailable");
        assertThat(handles).containsOnlyKeys("a");
    }

    @Test void missingOccupiedEndpointStopsAcceptingPlayersUntilGone() {
        registry.lifecycle(event(a, "created"));
        var handle = handles.get("a");
        var player = mock(Player.class);
        when(handle.getPlayersConnected()).thenReturn(List.of(player));
        when(api.listServers(any())).thenReturn(CompletableFuture.completedFuture(ListServersResponse.getDefaultInstance()));
        registry.reconcile().join();
        assertThat(handles).containsOnlyKeys("a");
        assertThat(registry.ready("a")).isEmpty();
        registry.lifecycle(event(a, "deleted"));
        assertThat(handles).isEmpty();
    }

    @Test void addressReplacementDoesNotEvictPlayersAtPreviousEndpoint() {
        registry.lifecycle(event(a, "created"));
        var old = handles.get("a");
        when(old.getPlayersConnected()).thenReturn(List.of(mock(Player.class)));
        var moved = a.toBuilder().setAddress(a.getAddress().toBuilder().setPort(25567)).build();
        registry.lifecycle(event(moved, "updated"));
        assertThat(registry.ready("a").orElseThrow().getServerInfo().getAddress().getPort()).isEqualTo(25567);
        assertThat(handles.get("a")).isSameAs(old);
        when(old.getPlayersConnected()).thenReturn(List.of());
        assertThat(registry.ready("a")).contains(handles.get("a"));
        assertThat(handles.get("a")).isNotSameAs(old);
    }

    @Test void verifiesIdReadinessAddressAndMembershipBeforeRegistering() {
        var member = UUID.randomUUID();
        var restricted = a.toBuilder().setVisibility(Visibility.VISIBILITY_PRIVATE)
                .addMemberUuids(member.toString()).build();
        assertThat(registry.assignment("different", restricted, member)).isEmpty();
        assertThat(registry.assignment("a", restricted.toBuilder().clearAddress().build(), member)).isEmpty();
        assertThat(registry.assignment("a", restricted.toBuilder().setPhase(SERVER_PHASE_DRAINING).build(), member)).isEmpty();
        assertThat(registry.assignment("a", restricted, UUID.randomUUID())).isEmpty();
        assertThat(handles).isEmpty();
        assertThat(registry.assignment("a", restricted, member)).isPresent();
        registry.lifecycle(event(a, "deleted"));
        assertThat(registry.assignment("a", restricted, member)).isEmpty();
    }

    private static ServerLifecycleEvent event(Server s, String change) {
        return ServerLifecycleEvent.newBuilder().setServer(s).setChange(change).build();
    }
}
