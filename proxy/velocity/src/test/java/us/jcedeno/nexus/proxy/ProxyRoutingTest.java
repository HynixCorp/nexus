package us.jcedeno.nexus.proxy;

import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.player.PlayerChooseInitialServerEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.proxy.ConnectionRequestBuilder;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import us.jcedeno.nexus.client.*;
import us.jcedeno.nexus.client.testing.FakeNexusEvents;
import us.jcedeno.nexus.proto.v1.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static us.jcedeno.nexus.client.NexusEvents.*;
import static us.jcedeno.nexus.proto.v1.ServerPhase.SERVER_PHASE_READY;

class ProxyRoutingTest {
    @TempDir Path dir;
    final ProxyServer proxy = mock(ProxyServer.class, RETURNS_DEEP_STUBS);
    final ControlPlaneClient api = mock(ControlPlaneClient.class);
    final Player player = mock(Player.class);
    final PlayerLocations locations = mock(PlayerLocations.class);
    final UUID id = UUID.randomUUID();
    NexusProxyPlugin plugin;
    final FakeNexusEvents bus = new FakeNexusEvents();
    final Server server = RoutingTest.server("match", SERVER_PHASE_READY, 2, 10)
            .toBuilder().setVisibility(Visibility.VISIBILITY_PUBLIC).build();

    @BeforeEach void configure() throws Exception {
        plugin = new NexusProxyPlugin(proxy, LoggerFactory.getLogger(getClass()), dir);
        plugin.api = api;
        plugin.settings = ProxySettings.load(dir, Map.of("NEXUS_METRICS_PORT", "0"));
        plugin.messages = Messages.load(dir);
        plugin.events = bus;
        when(player.getUniqueId()).thenReturn(id);
        when(player.getUsername()).thenReturn("Player");
        when(player.isActive()).thenReturn(true);
        when(proxy.getPlayer(id)).thenReturn(Optional.of(player));
        when(api.listServers(any())).thenReturn(CompletableFuture.completedFuture(ListServersResponse.getDefaultInstance()));
        when(api.touchProfile(any())).thenReturn(CompletableFuture.completedFuture(PlayerProfile.getDefaultInstance()));
    }

    private void start() throws Exception {
        plugin.startRouting(locations).join();
        plugin.onLogin(new PostLoginEvent(player));
    }

    private void assignment() {
        bus.publish(SUBJECT_PLAYER_ASSIGN, PlayerAssignmentEvent.newBuilder().setTicketId("ticket")
                .addPlayers(PlayerLocations.ref(player)).setServerId("match")
                .setAddress(Address.newBuilder().setHost("untrusted.invalid").setPort(2000)).build());
    }

    @Test void waitsForEveryBrokerSubscriptionAndReconcilesAgainAfterReconnect() throws Exception {
        plugin.events = mock(NexusEvents.class);
        Map<String, CompletableFuture<Void>> signals = new HashMap<>();
        when(plugin.events.subscribe(anyString(), any(), any())).thenAnswer(call -> {
            var sub = mock(NexusEvents.Subscription.class);
            var signal = new CompletableFuture<Void>();
            signals.put(call.getArgument(0), signal);
            when(sub.ready()).thenReturn(signal);
            return sub;
        });
        var startup = plugin.startRouting(locations);
        assertThat(signals).containsKeys(SUBJECT_PLAYER_ASSIGN, SUBJECT_PLAYER_MESSAGE, SUBJECT_SERVER_LIFECYCLE);
        signals.forEach((subject, signal) -> { if (!subject.equals(SUBJECT_PLAYER_MESSAGE)) signal.complete(null); });
        assertThat(plugin.routingReady()).isFalse();
        var initial = new PlayerChooseInitialServerEvent(player, mock(RegisteredServer.class));
        plugin.onInitial(initial);
        assertThat(initial.getInitialServer()).isEmpty();
        verify(player).disconnect(any(Component.class));
        verifyNoInteractions(api);
        var page = new CompletableFuture<ListServersResponse>();
        when(api.listServers(any())).thenReturn(page);
        signals.get(SUBJECT_PLAYER_MESSAGE).complete(null);
        plugin.resubscribed();
        verify(api).listServers(any());
        page.complete(ListServersResponse.getDefaultInstance());
        startup.join();
        assertThat(plugin.routingReady()).isTrue();
        verify(api, times(2)).listServers(any());
    }

    @Test void hubSupersedesAnAssignmentAndItsRedelivery() throws Exception {
        start();
        var slow = new CompletableFuture<Server>();
        when(api.getServer("match")).thenReturn(slow);
        assignment();
        plugin.hub(player);
        slow.complete(server);
        assignment();
        verify(api).getServer("match");
        verify(proxy, never()).registerServer(any());
        verify(player, never()).createConnectionRequest(any());
    }

    @Test void failedLookupIgnoresTheEventAddressAndOnlyRetriesTheCurrentTicket() throws Exception {
        start();
        when(api.getServer("match")).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("missing")));
        assignment();
        assignment();
        verify(player, times(2)).sendMessage(plugin.messages.get("unavailable"));
        plugin.hub(player);
        assignment();
        verify(api, times(2)).getServer("match");
        verify(proxy, never()).registerServer(any());
        verify(player, never()).createConnectionRequest(any());
    }

    @Test void reallocatedReservationMovesThePartyAndAnExplicitHubStillWins() throws Exception {
        start();
        var first = new CompletableFuture<Server>();
        var replacement = new CompletableFuture<Server>();
        when(api.getServer("match")).thenReturn(first);
        when(api.getServer("replacement")).thenReturn(replacement);
        assignment();
        plugin.transfer(List.of(id.toString()), "replacement", "ticket", "");
        plugin.transfer(List.of(id.toString()), "replacement", "ticket", "");
        verify(api).getServer("replacement");
        first.complete(server);
        verify(proxy, never()).registerServer(any());
        plugin.hub(player);
        replacement.complete(server.toBuilder().setId("replacement").build());
        plugin.transfer(List.of(id.toString()), "third", "ticket", "");
        verify(api, never()).getServer("third");
        verify(player, never()).createConnectionRequest(any());
    }

    @Test void anAssignmentSupersedesPartyWarpAndPendingJoin() throws Exception {
        start();
        var login = new CompletableFuture<ResolveHostResponse>();
        when(api.resolveHost(any())).thenReturn(login);
        var joined = plugin.join(player, "private.play.example", null);
        var warp = new CompletableFuture<Server>();
        when(api.getServer("party")).thenReturn(warp);
        bus.publish(SUBJECT_PARTY_PREFIX + "abc", PartyEvent.newBuilder().setType("warp").setTargetServerId("party")
                .addMemberUuids(id.toString()).build());
        when(api.getServer("match")).thenReturn(CompletableFuture.completedFuture(server));
        var handle = mock(RegisteredServer.class);
        when(proxy.registerServer(any())).thenAnswer(call -> {
            ServerInfo info = call.getArgument(0);
            assertThat(info.getAddress().getPort()).isEqualTo(server.getAddress().getPort());
            when(handle.getServerInfo()).thenReturn(info);
            when(proxy.getServer(info.getName())).thenReturn(Optional.of(handle));
            return handle;
        });
        var request = mock(ConnectionRequestBuilder.class);
        when(player.createConnectionRequest(handle)).thenReturn(request);
        when(request.connectWithIndication()).thenReturn(CompletableFuture.completedFuture(true));
        assignment();
        warp.complete(server.toBuilder().setId("party").build());
        login.complete(ResolveHostResponse.newBuilder().setDenyReason("old denial").build());
        joined.join();
        verify(proxy).registerServer(any());
        verify(player).createConnectionRequest(handle);
        verify(player, never()).sendMessage(any(Component.class));
        verify(player, never()).disconnect(any());
        plugin.onSwitch(new ServerPostConnectEvent(player, null));
        verify(locations).refresh(player);
    }

    @Test void publicCatalogCannotAdmitANonMemberAfterWorldBecomesPrivate() throws Exception {
        start();
        var handle = mock(RegisteredServer.class);
        when(proxy.registerServer(any())).thenAnswer(call -> {
            ServerInfo info = call.getArgument(0);
            when(handle.getServerInfo()).thenReturn(info);
            when(proxy.getServer(info.getName())).thenReturn(Optional.of(handle));
            return handle;
        });
        for (var kind : List.of(ServerKind.SERVER_KIND_PERSISTENT, ServerKind.SERVER_KIND_CUSTOM_GAME)) {
            var world = server.toBuilder().setKind(kind).build();
            bus.publish(SUBJECT_SERVER_LIFECYCLE, ServerLifecycleEvent.newBuilder().setServer(world).build());
            var restricted = world.toBuilder().setVisibility(Visibility.VISIBILITY_PRIVATE).build();
            when(api.getServer(world.getId())).thenReturn(CompletableFuture.completedFuture(restricted));
            var event = new ServerPreConnectEvent(player, handle);
            plugin.onPreConnect(event);
            assertThat(event.getResult().isAllowed()).isFalse();
        }
        verify(player, times(2)).sendMessage(plugin.messages.get("private-world"));
    }

    @Test void inSessionDenialIsAMessageAndInitialDenialDisconnects() throws Exception {
        start();
        var denied = ResolveHostResponse.newBuilder().setDenyReason("Members only").build();
        when(api.resolveHost(any())).thenReturn(CompletableFuture.completedFuture(denied));
        plugin.join(player, "private.test", null).join();
        verify(player).sendMessage(Component.text("Members only"));
        verify(player, never()).disconnect(any());
        var initial = new PlayerChooseInitialServerEvent(player, mock(RegisteredServer.class));
        plugin.join(player, "private.test", initial).join();
        assertThat(initial.getInitialServer()).isEmpty();
        verify(player).disconnect(Component.text("Members only"));
    }
}
