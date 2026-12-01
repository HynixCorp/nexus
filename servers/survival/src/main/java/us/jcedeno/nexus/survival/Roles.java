package us.jcedeno.nexus.survival;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/** Immutable access snapshot, also safe for Paper's profile verification thread. */
record Roles(UUID owner, Set<UUID> members, Set<UUID> admins) {
    enum Role {
        OWNER, ADMIN, MEMBER, VISITOR;

        boolean managesWorld() {
            return this == OWNER || this == ADMIN;
        }

        List<String> permissions() {
            return switch (this) {
                case OWNER -> OWNER_PERMISSIONS;
                case ADMIN -> ADMIN_PERMISSIONS;
                default -> List.of();
            };
        }
    }

    /** Outcome of checking whether one profile may ban, kick or pardon another. */
    enum Moderation {
        ALLOWED,
        /** The actor is neither the owner nor an admin. */
        NOT_MANAGER,
        /** A manager cannot act against their own profile. */
        SELF,
        /** The target is the owner, or an admin and the actor is not the owner. */
        PROTECTED
    }

    /** These vanilla commands have no player targets. */
    private static final List<String> ADMIN_PERMISSIONS = List.of(
        "minecraft.command.time", "minecraft.command.weather", "minecraft.command.banlist",
        "minecraft.command.gamerule", "minecraft.command.difficulty", "minecraft.command.worldborder"
    );
    private static final List<String> OWNER_PERMISSIONS = Stream.concat(ADMIN_PERMISSIONS.stream(), Stream.of(
        "minecraft.command.gamemode", "minecraft.command.teleport", "minecraft.command.tp", "minecraft.command.whitelist"
    )).toList();

    Roles {
        members = Set.copyOf(members);
        admins = Set.copyOf(admins);
    }

    Role of(UUID id) {
        if (id == null) return Role.VISITOR;
        if (id.equals(owner)) return Role.OWNER;
        if (!members.contains(id)) return Role.VISITOR;
        return admins.contains(id) ? Role.ADMIN : Role.MEMBER;
    }

    /**
     * Decides whether {@code actor} may ban, kick or pardon {@code target}. Admins moderate members
     * and visitors. Only the owner can act against an admin, and nobody can act against the owner.
     */
    Moderation moderation(UUID actor, UUID target) {
        Role acting = of(actor);
        if (!acting.managesWorld()) return Moderation.NOT_MANAGER;
        if (actor.equals(target)) return Moderation.SELF;
        Role subject = of(target);
        if (subject == Role.OWNER || subject == Role.ADMIN && acting != Role.OWNER) return Moderation.PROTECTED;
        return Moderation.ALLOWED;
    }
}
