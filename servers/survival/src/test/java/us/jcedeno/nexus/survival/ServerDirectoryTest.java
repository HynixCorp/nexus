package us.jcedeno.nexus.survival;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import us.jcedeno.nexus.client.ControlPlaneClient;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.status.ServerContext;
import us.jcedeno.nexus.proto.v1.Server;
import us.jcedeno.nexus.proto.v1.StopServerRequest;

class ServerDirectoryTest {
    final UUID owner = UUID.randomUUID(), target = UUID.randomUUID();
    final Player actor = mock(Player.class);
    final ControlPlaneClient client = mock(ControlPlaneClient.class);
    final SurvivalPlugin plugin = mock(SurvivalPlugin.class);
    final YamlConfiguration config = new YamlConfiguration();
    final Server record = Server.newBuilder().setId("alpha").setOwnerUuid(owner.toString()).build();
    final Server withMember = record.toBuilder().addMemberUuids(target.toString()).build();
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
        when(plugin.admin(actor)).thenReturn(true);
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        when(actor.getUniqueId()).thenReturn(owner);
        directory = new ServerDirectory(plugin);
    }

    @AfterEach void close() { bukkit.close(); }

    @Test void failedWriteRollsBackPreviewWithoutEverGrantingAdmin() {
        var request = ServerEdit.membership(record, owner, target, Roles.Role.MEMBER);
        var write = new CompletableFuture<Server>();
        when(client.updateServer(request)).thenReturn(write);
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(record));
        directory.edit(actor, request, target, "Alex");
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
        var request = ServerEdit.membership(withMember, owner, target, Roles.Role.ADMIN);
        when(client.updateServer(request)).thenReturn(CompletableFuture.completedFuture(ServerEdit.preview(withMember, request)));
        directory.edit(actor, request, target, "Alex");
        oldRead.complete(record);
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.ADMIN);
        assertThat(config.getStringList("roles.admins")).isEmpty();
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(record));
        directory.refresh();
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.VISITOR);
    }

    @Test void migratesOnlyConfirmedMembersAndClearsLegacyStateOnlyAfterConfirmation() {
        config.set("roles.admins", List.of(target.toString(), UUID.randomUUID().toString()));
        directory = new ServerDirectory(plugin);
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.VISITOR);
        var request = ServerEdit.membership(withMember, owner, target, Roles.Role.ADMIN);
        var pending = new CompletableFuture<Server>();
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(withMember));
        when(client.updateServer(request)).thenReturn(pending);
        directory.refresh();
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.MEMBER);
        assertThat(config.getStringList("roles.admins")).containsExactly(target.toString());
        pending.complete(ServerEdit.preview(withMember, request));
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.ADMIN);
        assertThat(config.getStringList("roles.admins")).isEmpty();

        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(withMember));
        directory = new ServerDirectory(plugin);
        directory.refresh();
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.MEMBER);
        verify(client, times(1)).updateServer(request);
    }

    @Test void deniedLegacyMigrationKeepsThePendingUuidWithoutGrantingAccess() {
        config.set("roles.admins", List.of(target.toString()));
        directory = new ServerDirectory(plugin);
        var request = ServerEdit.membership(withMember, owner, target, Roles.Role.ADMIN);
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(withMember));
        when(client.updateServer(request)).thenReturn(CompletableFuture.failedFuture(
            new NexusRpcException("permission_denied", "This field cannot be updated from the server")));
        directory.refresh();
        directory.refresh();
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.MEMBER);
        assertThat(config.getStringList("roles.admins")).containsExactly(target.toString());
        verify(client, times(1)).updateServer(request);
    }

    @Test void missingAdminSupportDoesNotReportAnEditAsSaved() {
        var request = ServerEdit.membership(withMember, owner, target, Roles.Role.ADMIN);
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(withMember));
        when(client.updateServer(request)).thenReturn(CompletableFuture.completedFuture(withMember));
        directory.refresh();
        directory.edit(actor, request, target, "Alex");
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.MEMBER);
        verify(plugin).notice(actor, "admin-change-unavailable");
        verify(plugin, never()).notice(actor, "saved");
    }

    @Test void standaloneMembersCanBePromotedAndDemotedLocally() {
        when(plugin.api.standalone()).thenReturn(true);
        config.set("roles.members", List.of(target.toString()));
        directory = new ServerDirectory(plugin);
        directory.edit(actor, ServerEdit.membership(directory.confirmed(), owner, target, Roles.Role.ADMIN), target, "Alex");
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.ADMIN);
        assertThat(config.getStringList("roles.admins")).containsExactly(target.toString());
        directory = new ServerDirectory(plugin);
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.ADMIN);
        directory.edit(actor, ServerEdit.membership(directory.confirmed(), owner, target, Roles.Role.MEMBER), target, "Alex");
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.MEMBER);
        assertThat(config.getStringList("roles.admins")).isEmpty();
        directory.sleep(actor);
        verifyNoInteractions(client);
    }

    @Test void aConfirmedAdminCanEditPresentationAndSleepButCannotEditMembership() {
        Player admin = mock(Player.class);
        when(admin.getUniqueId()).thenReturn(target);
        when(plugin.admin(admin)).thenAnswer(ignored -> directory.roles().of(target).managesWorld());
        var world = withMember.toBuilder().addAdminMemberUuids(target.toString()).build();
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(world));
        directory.refresh();
        var presentation = ServerEdit.by("alpha", target).setMotd("New MOTD").build();
        when(client.updateServer(presentation)).thenReturn(CompletableFuture.completedFuture(ServerEdit.preview(world, presentation)));
        directory.edit(admin, presentation, null, null);
        assertThat(directory.confirmed().getMotd()).isEqualTo("New MOTD");
        var membership = ServerEdit.membership(world, target, UUID.randomUUID(), Roles.Role.MEMBER);
        directory.edit(admin, membership, null, null);
        verify(client, never()).updateServer(membership);
        var stop = StopServerRequest.newBuilder().setId("alpha").setActorUuid(target.toString())
            .setReason("Manager requested hibernation in game").build();
        when(client.stopServer(stop)).thenReturn(CompletableFuture.completedFuture(world));
        directory.sleep(admin);
        verify(plugin).notice(admin, "sleeping");
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(withMember));
        directory.refresh();
        directory.sleep(admin);
        verify(client, times(1)).stopServer(stop);
    }

    @Test void restoreNoticeRequiresActualRestoreTelemetry() {
        String prefix = "nexus_agent_snapshot_duration_seconds_sum{operation=";
        assertThat(RestoreNotice.seconds(prefix + "\"backup\"} 2.1")).isEmpty();
        assertThat(RestoreNotice.seconds(prefix + "\"restore\"} 3.8\n")).hasValue(4);
        assertThat(RestoreNotice.seconds(prefix + "\"restore\"} NaN")).isEmpty();
    }

    @Test void readsPlanWhenProjectedAndSkipsTheUnavailableProfileRpc() {
        config.set("plan", "standalone");
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(record));
        directory.refresh();
        assertThat(directory.plan()).isEmpty();
        when(plugin.api.context().setting("plan")).thenReturn(Optional.of("plus"));
        assertThat(directory.plan()).isEqualTo("plus");
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(record.toBuilder()
            .putSettings("plan", "pro").build()));
        directory.refresh();
        assertThat(directory.plan()).isEqualTo("pro");
        verify(client, never()).getProfile(anyString());
    }
}
