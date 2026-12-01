package us.jcedeno.nexus.survival;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import us.jcedeno.nexus.client.ControlPlaneClient;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.status.ServerContext;
import us.jcedeno.nexus.proto.v1.Server;

class ServerDirectoryTest {
    final UUID owner = UUID.randomUUID(), target = UUID.randomUUID();
    final Player actor = mock(Player.class);
    final ControlPlaneClient client = mock(ControlPlaneClient.class);
    final SurvivalPlugin plugin = mock(SurvivalPlugin.class);
    final YamlConfiguration config = new YamlConfiguration();
    final Server record = Server.newBuilder().setId("alpha").setOwnerUuid(owner.toString()).build();
    MockedStatic<Bukkit> bukkit;
    ServerDirectory directory;

    @BeforeEach void setup() {
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
        plugin.api = mock(NexusApi.class);
        var context = mock(ServerContext.class);
        when(context.ownerUuid()).thenReturn(Optional.of(owner.toString()));
        when(context.serverId()).thenReturn("alpha");
        when(context.displayName()).thenReturn("Alpha");
        when(plugin.api.context()).thenReturn(context);
        when(plugin.api.controlPlane()).thenReturn(client);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.owner(actor)).thenReturn(true);
        when(actor.getUniqueId()).thenReturn(owner);
        when(client.getProfile(owner.toString())).thenReturn(new CompletableFuture<>());
        directory = new ServerDirectory(plugin);
    }

    @AfterEach void close() { bukkit.close(); }

    @Test void failedWriteRollsBackPreviewWithoutEverGrantingAdmin() {
        var request = ServerEdit.membership("alpha", owner, target, false);
        var write = new CompletableFuture<Server>();
        when(client.updateServer(request)).thenReturn(write);
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(record));
        directory.edit(actor, request, target, "Alex", true);
        assertThat(directory.display().getMemberUuidsList()).contains(target.toString());
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.VISITOR);
        write.completeExceptionally(new IllegalStateException("Denied"));
        assertThat(directory.display().getMemberUuidsList()).isEmpty();
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.VISITOR);
        verify(plugin).notice(actor, "rpc-error");
    }

    @Test void staleReadCannotUndoNewWriteAndLaterRevocationRemovesDelegation() {
        var oldRead = new CompletableFuture<Server>();
        when(client.getServer("alpha")).thenReturn(oldRead);
        directory.refresh();
        var request = ServerEdit.membership("alpha", owner, target, false);
        when(client.updateServer(request)).thenReturn(CompletableFuture.completedFuture(ServerEdit.preview(record, request)));
        directory.edit(actor, request, target, "Alex", true);
        oldRead.complete(record);
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.ADMIN);
        assertThat(config.getStringList("roles.admins")).containsExactly(target.toString());
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(record));
        directory.refresh();
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.VISITOR);
        assertThat(config.getStringList("roles.admins")).isEmpty();
    }

    @Test void localFallbackAdminsAreTrustedUntilDirectorySuppliesMembership() {
        config.set("roles.admins", List.of(target.toString()));
        directory = new ServerDirectory(plugin);
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.ADMIN);
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(record));
        directory.refresh();
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.VISITOR);
    }

    @Test void existingMembersCanBePromotedAndDemotedLocally() {
        config.set("roles.members", List.of(target.toString()));
        directory = new ServerDirectory(plugin);
        var request = ServerEdit.membership("alpha", owner, target, false);
        directory.edit(actor, request, target, "Alex", true);
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.ADMIN);
        directory.edit(actor, request, target, "Alex", false);
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.MEMBER);
        verifyNoInteractions(client);
    }

    @Test void restoreNoticeRequiresActualRestoreTelemetry() {
        String prefix = "nexus_agent_snapshot_duration_seconds_sum{operation=";
        assertThat(RestoreNotice.seconds(prefix + "\"backup\"} 2.1")).isEmpty();
        assertThat(RestoreNotice.seconds(prefix + "\"restore\"} 3.8\n")).hasValue(4);
        assertThat(RestoreNotice.seconds(prefix + "\"restore\"} NaN")).isEmpty();
    }
}
