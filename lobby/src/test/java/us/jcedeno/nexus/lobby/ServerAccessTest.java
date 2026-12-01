package us.jcedeno.nexus.lobby;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.proto.v1.Server;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.proto.v1.Visibility;

class ServerAccessTest {
    private final Server server = Server.newBuilder().setId("world").setKind(ServerKind.SERVER_KIND_PERSISTENT)
        .setOwnerUuid("owner").addMemberUuids("admin").addMemberUuids("member")
        .addAdminMemberUuids("admin").addAdminMemberUuids("orphan").build();

    @Test void presentsConfirmedRolesAndReservesManagementForOwnersAndAdmins() {
        assertThat(ServerAccess.of(server, "owner")).isEqualTo(ServerAccess.OWNER);
        assertThat(ServerAccess.of(server, "admin")).isEqualTo(ServerAccess.ADMIN);
        assertThat(ServerAccess.of(server, "member")).isEqualTo(ServerAccess.MEMBER);
        assertThat(ServerAccess.of(server, "orphan")).isEqualTo(ServerAccess.GUEST);
        assertThat(ServerAccess.of(server, "owner").managesServer()).isTrue();
        assertThat(ServerAccess.of(server, "admin").managesServer()).isTrue();
        assertThat(ServerAccess.of(server, "member").managesServer()).isFalse();
    }

    @Test void letsOnlyTheOwnerDelegateToExistingMembersWithoutChangingMembership() {
        var promote = ServerAccess.adminChange(server, "owner", "member", true);
        var demote = ServerAccess.adminChange(server, "owner", "admin", false);
        assertThat(promote.getId()).isEqualTo("world");
        assertThat(promote.getActorUuid()).isEqualTo("owner");
        assertThat(promote.getAddAdminMemberUuidsList()).containsExactly("member");
        assertThat(promote.getAddMemberUuidsList()).isEmpty();
        assertThat(demote.getRemoveAdminMemberUuidsList()).containsExactly("admin");
        assertThat(demote.getRemoveMemberUuidsList()).isEmpty();
        assertThatThrownBy(() -> ServerAccess.adminChange(server, "admin", "member", true))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ServerAccess.adminChange(server, "owner", "orphan", true))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void permitsDirectGuestInvitesForUnlistedWorldsWithWakePolicy() {
        var unlisted = server.toBuilder().setVisibility(Visibility.VISIBILITY_UNLISTED).build();
        assertThat(ServerAccess.acceptsGuests(unlisted)).isTrue();
        assertThat(ServerAccess.allowsGuestWake(unlisted)).isTrue();
        assertThat(ServerAccess.allowsGuestWake(unlisted.toBuilder().putSettings("wakeOnJoin", "false").build())).isFalse();
        assertThat(ServerAccess.acceptsGuests(server.toBuilder().setVisibility(Visibility.VISIBILITY_PRIVATE).build())).isFalse();
    }
}
