package us.jcedeno.nexus.survival;

import java.util.LinkedHashSet;
import java.util.UUID;
import us.jcedeno.nexus.proto.v1.Server;
import us.jcedeno.nexus.proto.v1.UpdateServerRequest;
import us.jcedeno.nexus.proto.v1.Visibility;

/** Platform edits carry the authenticated owner's UUID and only touch the selected fields. */
final class ServerEdit {
    private ServerEdit() {}

    static UpdateServerRequest.Builder by(String server, UUID owner) {
        return UpdateServerRequest.newBuilder().setId(server).setActorUuid(owner.toString());
    }

    static UpdateServerRequest membership(String server, UUID owner, UUID target, boolean remove) {
        if (owner.equals(target)) throw new IllegalArgumentException("Cannot change owner's role");
        var edit = by(server, owner);
        return (remove ? edit.addRemoveMemberUuids(target.toString()) : edit.addAddMemberUuids(target.toString())).build();
    }

    static Server preview(Server server, UpdateServerRequest change) {
        var next = server.toBuilder();
        if (change.hasVisibility()) next.setVisibility(change.getVisibility());
        if (change.hasMotd()) next.setMotd(change.getMotd());
        var members = new LinkedHashSet<>(server.getMemberUuidsList());
        members.removeAll(change.getRemoveMemberUuidsList());
        members.addAll(change.getAddMemberUuidsList());
        return next.clearMemberUuids().addAllMemberUuids(members).build();
    }

    static Visibility visibility(String choice) {
        return switch (choice) {
            case "public" -> Visibility.VISIBILITY_PUBLIC;
            case "private" -> Visibility.VISIBILITY_PRIVATE;
            case "unlisted" -> Visibility.VISIBILITY_UNLISTED;
            default -> throw new IllegalArgumentException("Invalid visibility: " + choice);
        };
    }
}
