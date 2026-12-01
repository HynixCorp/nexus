package us.jcedeno.nexus.survival;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Immutable access snapshot, also safe for Paper's profile verification thread. */
record Roles(UUID owner, Set<UUID> members, Set<UUID> admins) {
    enum Role {
        OWNER, ADMIN, MEMBER, VISITOR;

        boolean managesWorld() {
            return this == OWNER || this == ADMIN;
        }

        List<String> permissions() {
            return managesWorld() ? ADMIN_PERMISSIONS : List.of();
        }
    }

    private static final List<String> ADMIN_PERMISSIONS = List.of(
        "minecraft.command.gamemode", "minecraft.command.teleport", "minecraft.command.tp",
        "minecraft.command.time", "minecraft.command.weather", "minecraft.command.kick",
        "minecraft.command.ban", "minecraft.command.banlist", "minecraft.command.pardon",
        "minecraft.command.whitelist", "minecraft.command.gamerule", "minecraft.command.difficulty",
        "minecraft.command.worldborder"
    );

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
}
