package us.jcedeno.nexus.survival;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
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
        plugin.moderation = mock(WorldModeration.class);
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

    @Test void initialAndRefreshedOwnersAreCheckedForLegacyBans() {
        verify(plugin.moderation).pardonOwner(owner);
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(
            record.toBuilder().setOwnerUuid(target.toString()).build()));
        directory.refresh();
        verify(plugin.moderation).pardonOwner(target);
    }

    @Test void failedWriteRollsBackThePreviewAndReloadsTheConfirmedRecord() {
        var request = ServerEdit.by("alpha", owner).setMotd("New MOTD").build();
        var write = new CompletableFuture<Server>();
        when(client.updateServer(request)).thenReturn(write);
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(record));
        directory.edit(actor, request, null, null);
        assertThat(directory.display().getMotd()).isEqualTo("New MOTD");
        assertThat(directory.confirmed().getMotd()).isEmpty();
        write.completeExceptionally(new IllegalStateException("Denied"));
        assertThat(directory.display().getMotd()).isEmpty();
        verify(plugin).notice(actor, "rpc-error");
        verify(client).getServer("alpha");
    }

    @Test void staleReadCannotUndoNewWriteAndLaterRevocationRemovesDelegation() {
        var world = withMember.toBuilder().addAdminMemberUuids(target.toString()).build();
        var oldRead = new CompletableFuture<Server>();
        when(client.getServer("alpha")).thenReturn(oldRead);
        directory.refresh();
        var request = ServerEdit.by("alpha", owner).setMotd("New MOTD").build();
        when(client.updateServer(request)).thenReturn(CompletableFuture.completedFuture(ServerEdit.preview(world, request)));
        directory.edit(actor, request, null, null);
        oldRead.complete(record);
        assertThat(directory.confirmed().getMotd()).isEqualTo("New MOTD");
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.ADMIN);
        assertThat(config.getStringList("roles.admins")).isEmpty();
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(record));
        directory.refresh();
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.VISITOR);
    }

    @Test void aManagedWorldNeverSendsRosterChangesWithItsOwnCredential() {
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(withMember));
        directory.refresh();
        UUID stranger = UUID.randomUUID();
        for (var change : List.of(
            ServerEdit.membership(withMember, owner, stranger, Roles.Role.MEMBER),
            ServerEdit.membership(withMember, owner, target, Roles.Role.ADMIN),
            ServerEdit.membership(withMember, owner, target, Roles.Role.VISITOR),
            ServerEdit.by("alpha", owner).addRemoveAdminMemberUuids(target.toString()).build(),
            // A presentation change cannot carry a roster change along with it.
            ServerEdit.by("alpha", owner).setMotd("Hello").addAddMemberUuids(stranger.toString()).build())) {
            directory.edit(actor, change, target, "Alex");
        }
        verify(client, never()).updateServer(any());
        verify(plugin, times(5)).notice(actor, "roster-elsewhere");
        verify(plugin, never()).notice(actor, "saved");
        assertThat(directory.display()).isEqualTo(withMember);
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.MEMBER);
        assertThat(directory.roles().of(stranger)).isEqualTo(Roles.Role.VISITOR);
    }

    @Test void rosterChangesMadeElsewhereArriveWithTheNextRead() {
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(withMember));
        directory.refresh();
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.MEMBER);
        assertThat(config.getStringList("roles.members")).containsExactly(target.toString());
        var promoted = withMember.toBuilder().addAdminMemberUuids(target.toString()).build();
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(promoted));
        directory.refresh();
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.ADMIN);
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(record));
        directory.refresh();
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.VISITOR);
        assertThat(config.getStringList("roles.members")).isEmpty();
        verify(client, never()).updateServer(any());
    }

    @Test void legacyAdminsGrantNothingAndClearOnlyWhenTheDirectoryResolvesThem() {
        UUID departed = UUID.randomUUID(), waiting = UUID.randomUUID();
        var logger = mock(Logger.class);
        when(plugin.getLogger()).thenReturn(logger);
        config.set("roles.admins", List.of(target.toString(), departed.toString(), waiting.toString()));
        directory = new ServerDirectory(plugin);
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.VISITOR);
        var members = withMember.toBuilder().addMemberUuids(waiting.toString()).build();
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(members));
        directory.refresh();
        directory.refresh();
        // Members keep member access. The entry whose membership ended is dropped.
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.MEMBER);
        assertThat(directory.roles().of(waiting)).isEqualTo(Roles.Role.MEMBER);
        assertThat(config.getStringList("roles.admins")).containsExactlyInAnyOrder(target.toString(), waiting.toString());
        assertThat(directory.pendingLegacyAdmins()).isEqualTo(2);
        verify(logger, times(1)).warning(contains("My Servers"));

        // The owner promotes one of them in the lobby. Only that entry clears.
        when(client.getServer("alpha")).thenReturn(CompletableFuture.completedFuture(
            members.toBuilder().addAdminMemberUuids(target.toString()).build()));
        directory.refresh();
        assertThat(directory.roles().of(target)).isEqualTo(Roles.Role.ADMIN);
        assertThat(directory.roles().of(waiting)).isEqualTo(Roles.Role.MEMBER);
        assertThat(config.getStringList("roles.admins")).containsExactly(waiting.toString());
        assertThat(directory.pendingLegacyAdmins()).isEqualTo(1);
        verify(client, never()).updateServer(any());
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
        when(plugin.owner(any())).thenReturn(false);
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
