package us.jcedeno.nexus.lobby;

import static us.jcedeno.nexus.proto.v1.ServerKind.SERVER_KIND_PERSISTENT;
import static us.jcedeno.nexus.proto.v1.Visibility.VISIBILITY_PUBLIC;
import static us.jcedeno.nexus.proto.v1.Visibility.VISIBILITY_UNLISTED;

import us.jcedeno.nexus.proto.v1.Server;
import us.jcedeno.nexus.proto.v1.UpdateServerRequest;

/** Roles shown in My Servers and visibility checks for direct invites. */
enum ServerAccess {
    OWNER("owner"), ADMIN("admin"), MEMBER("member"), GUEST("guest");

    final String label;

    ServerAccess(String label) {
        this.label = label;
    }

    static ServerAccess of(Server server, String player) {
        if (player.isBlank()) return GUEST;
        if (server.getOwnerUuid().equals(player)) return OWNER;
        if (!server.getMemberUuidsList().contains(player)) return GUEST;
        return server.getKind() == SERVER_KIND_PERSISTENT && server.getAdminMemberUuidsList().contains(player) ? ADMIN : MEMBER;
    }

    boolean managesServer() {
        return this == OWNER || this == ADMIN;
    }

    static boolean acceptsGuests(Server server) {
        return server.getVisibility() == VISIBILITY_PUBLIC || server.getVisibility() == VISIBILITY_UNLISTED;
    }

    static boolean allowsGuestWake(Server server) {
        return acceptsGuests(server) && !server.getSettingsOrDefault("wakeOnJoin", "").equals("false");
    }

    static UpdateServerRequest adminChange(Server server, String owner, String member, boolean promote) {
        var role = of(server, member);
        if (server.getKind() != SERVER_KIND_PERSISTENT || of(server, owner) != OWNER || (role != MEMBER && role != ADMIN)) {
            throw new IllegalArgumentException("Only a persistent world's owner can change a member's admin role");
        }
        var request = UpdateServerRequest.newBuilder().setActorUuid(owner).setId(server.getId());
        return (promote ? request.addAddAdminMemberUuids(member) : request.addRemoveAdminMemberUuids(member)).build();
    }
}
