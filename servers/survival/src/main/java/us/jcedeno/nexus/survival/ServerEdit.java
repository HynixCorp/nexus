package us.jcedeno.nexus.survival;

import java.util.LinkedHashSet;
import java.util.UUID;
import us.jcedeno.nexus.proto.v1.Server;
import us.jcedeno.nexus.proto.v1.UpdateServerRequest;
import us.jcedeno.nexus.proto.v1.Visibility;

/** Constructs role edits and previews directory changes without changing access. */
final class ServerEdit {
    private ServerEdit() {}

    static UpdateServerRequest.Builder by(String server, UUID actor) {
        return UpdateServerRequest.newBuilder().setId(server).setActorUuid(actor.toString());
    }

    static UpdateServerRequest membership(Server server, UUID owner, UUID target, Roles.Role role) {
        if (owner.equals(target)) throw new IllegalArgumentException("Cannot change owner's role");
        var edit = by(server.getId(), owner);
        String id = target.toString();
        boolean member = server.getMemberUuidsList().contains(id);
        return switch (role) {
            case ADMIN -> {
                if (!member) throw new IllegalArgumentException("An admin must be a current member");
                yield edit.addAddAdminMemberUuids(id).build();
            }
            case MEMBER -> (member ? edit.addRemoveAdminMemberUuids(id) : edit.addAddMemberUuids(id)).build();
            case VISITOR -> edit.addRemoveMemberUuids(id).build();
            case OWNER -> throw new IllegalArgumentException("Cannot assign the owner's role");
        };
    }

    static boolean changesAdmins(UpdateServerRequest change) {
        return change.getAddAdminMemberUuidsCount() + change.getRemoveAdminMemberUuidsCount() > 0;
    }

    static boolean changesMembership(UpdateServerRequest change) {
        return changesAdmins(change) || change.getAddMemberUuidsCount() + change.getRemoveMemberUuidsCount() > 0;
    }

    static boolean confirmsAdmins(Server server, UpdateServerRequest change) {
        var admins = server.getAdminMemberUuidsList();
        return admins.containsAll(change.getAddAdminMemberUuidsList()) &&
            change.getRemoveAdminMemberUuidsList().stream().noneMatch(admins::contains);
    }

    static Server preview(Server server, UpdateServerRequest change) {
        var next = server.toBuilder();
        if (change.hasVisibility()) next.setVisibility(change.getVisibility());
        if (change.hasMotd()) next.setMotd(change.getMotd());
        var members = new LinkedHashSet<>(server.getMemberUuidsList());
        members.addAll(change.getAddMemberUuidsList());
        members.removeAll(change.getRemoveMemberUuidsList());
        var admins = new LinkedHashSet<>(server.getAdminMemberUuidsList());
        admins.addAll(change.getAddAdminMemberUuidsList());
        admins.retainAll(members);
        admins.removeAll(change.getRemoveAdminMemberUuidsList());
        return next.clearMemberUuids().addAllMemberUuids(members)
            .clearAdminMemberUuids().addAllAdminMemberUuids(admins).build();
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
