package us.jcedeno.nexus.lobby;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static us.jcedeno.nexus.proto.v1.ServerPhase.SERVER_PHASE_HIBERNATED;
import static us.jcedeno.nexus.proto.v1.ServerPhase.SERVER_PHASE_READY;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import us.jcedeno.nexus.client.ControlPlaneClient;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.core.plan.PlanPause;
import us.jcedeno.nexus.proto.v1.*;

class LobbyTransfersTest {
    private final LobbyPlugin plugin = mock(LobbyPlugin.class);
    private final Player guest = mock(Player.class);
    private final ControlPlaneClient client = mock(ControlPlaneClient.class);
    private final UUID guestId = UUID.randomUUID();
    private final LobbyTransfers transfers = new LobbyTransfers(plugin);
    private final Server world = Server.newBuilder().setId("srv-castle").setDisplayName("Castle")
        .setPhase(SERVER_PHASE_HIBERNATED).setKind(ServerKind.SERVER_KIND_PERSISTENT).build();
    private final StartServerRequest wake = StartServerRequest.newBuilder().setId(world.getId())
        .setActorUuid(guestId.toString()).setReason("lobby-join").build();

    @BeforeEach void setup() {
        plugin.ui = mock(LobbyUi.class);
        plugin.players = mock(LobbyPlayers.class);
        plugin.backend = new LobbyBackend(client, null, false);
        when(guest.getUniqueId()).thenReturn(guestId);
        when(plugin.ui.screen(eq(guest), eq("progress"), any(), any())).thenReturn(mock(LobbyUi.Screen.class));
        when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        when(plugin.players.session(guest)).thenReturn(new LobbyPlayers.Session());
        doAnswer(invocation -> {
            CompletableFuture<Server> future = invocation.getArgument(1);
            Consumer<Server> accept = invocation.getArgument(2);
            Consumer<Throwable> reject = invocation.getArgument(3);
            future.whenComplete((record, failure) -> {
                if (failure == null) accept.accept(record);
                else reject.accept(failure);
            });
            return null;
        }).when(plugin).receive(eq(guest), any(), any(), any());
    }

    @ParameterizedTest
    @EnumSource(value = Visibility.class, names = {"VISIBILITY_PUBLIC", "VISIBILITY_UNLISTED"})
    void guestWakeWaitsForAuthorizationAndTransfersExactlyOnce(Visibility visibility) throws Exception {
        Server sleeping = world.toBuilder().setVisibility(visibility).build();
        var start = new CompletableFuture<Server>();
        when(client.startServer(wake)).thenReturn(start);
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(() -> Bukkit.getPlayer(guestId)).thenReturn(guest);
            transfers.join(guest, sleeping, () -> {});
            transfers.join(guest, sleeping, () -> {});
            var ready = ServerLifecycleEvent.newBuilder().setServer(sleeping.toBuilder().setPhase(SERVER_PHASE_READY)).build();
            transfers.lifecycle(ready);
            verify(guest, never()).sendPluginMessage(any(), anyString(), any());
            start.complete(sleeping);
            transfers.lifecycle(ready);
        }
        verify(client, times(1)).startServer(wake);
        verifyNoMoreInteractions(client);
        verify(plugin.ui).say(guest, "transfer.waking", "server", "Castle");
        ArgumentCaptor<byte[]> message = ArgumentCaptor.forClass(byte[].class);
        verify(guest).sendPluginMessage(eq(plugin), eq(LobbyTransfers.CHANNEL), message.capture());
        try (var bytes = new DataInputStream(new ByteArrayInputStream(message.getValue()))) {
            assertThat(bytes.readUTF()).isEqualTo("Connect");
            assertThat(bytes.readUTF()).isEqualTo(world.getId());
        }
    }

    @ParameterizedTest
    @CsvSource({"resource_exhausted,transfer.wake-limited", "permission_denied,transfer.wake-denied"})
    void rejectedWakeDoesNotRetryThroughHostnameOrTransfer(String code, String notice) {
        Server sleeping = world.toBuilder().setVisibility(Visibility.VISIBILITY_PUBLIC).build();
        var start = new CompletableFuture<Server>();
        when(client.startServer(wake)).thenReturn(start);
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(() -> Bukkit.getPlayer(guestId)).thenReturn(guest);
            transfers.join(guest, sleeping, () -> {});
            var ready = ServerLifecycleEvent.newBuilder().setServer(sleeping.toBuilder().setPhase(SERVER_PHASE_READY)).build();
            transfers.lifecycle(ready);
            start.completeExceptionally(new NexusRpcException(code, "Wake rejected"));
            transfers.lifecycle(ready);
        }
        verify(plugin.ui).say(guest, notice);
        verify(guest, never()).sendPluginMessage(any(), anyString(), any());
        verify(client).startServer(wake);
        verifyNoMoreInteractions(client);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "false|this server exceeds the owner's current plan; upgrade the plan or delete another server to use it",
        "true|server is unavailable to wake"})
    void pausedServerExplainsThePlanLimitInsteadOfWaking(boolean marked, String detail) {
        Server sleeping = world.toBuilder().setVisibility(Visibility.VISIBILITY_PUBLIC).build();
        if (marked) sleeping = sleeping.toBuilder().addTags(PlanPause.TAG).build();
        var start = new CompletableFuture<Server>();
        when(client.startServer(wake)).thenReturn(start);
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(() -> Bukkit.getPlayer(guestId)).thenReturn(guest);
            transfers.join(guest, sleeping, () -> {});
            start.completeExceptionally(new NexusRpcException("failed_precondition", detail));
            transfers.lifecycle(ServerLifecycleEvent.newBuilder().setServer(sleeping.toBuilder().setPhase(SERVER_PHASE_READY)).build());
        }
        verify(plugin).paused(guest, sleeping);
        verify(plugin, never()).error(any(), any());
        verify(guest, never()).sendPluginMessage(any(), anyString(), any());
        verify(client).startServer(wake);
        verifyNoMoreInteractions(client);
    }

    @org.junit.jupiter.api.Test
    void otherStartFailuresKeepTheirOwnMessage() {
        Server sleeping = world.toBuilder().setVisibility(Visibility.VISIBILITY_PUBLIC).build();
        var failure = new NexusRpcException("failed_precondition", "a terminated server cannot be restarted");
        when(client.startServer(wake)).thenReturn(CompletableFuture.failedFuture(failure));
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(() -> Bukkit.getPlayer(guestId)).thenReturn(guest);
            transfers.join(guest, sleeping, () -> {});
        }
        verify(plugin, never()).paused(any(), any());
        verify(plugin).error(eq(guest), any());
    }
}
